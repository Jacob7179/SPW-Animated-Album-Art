@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class, androidx.compose.runtime.InternalComposeApi::class)
package com.spw.animated.album.art

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import com.xuncorp.spw.workshop.api.*
import com.xuncorp.spw.workshop.api.hook.*
import kotlinx.coroutines.*
import java.nio.file.*
import java.nio.file.Path
import androidx.compose.ui.graphics.Path as DrawPath
import kotlin.math.roundToInt

class MainPlugin(context:PluginContext):SpwPlugin(context){
    private val handles=mutableListOf<HookHandle>()
    @Volatile private var enabled=false
    private var settings:com.xuncorp.spw.workshop.api.config.ConfigHelper?=null
    @Volatile private var pauseLoops=true
    @Volatile private var playbackSpeed=1.0
    private lateinit var ffmpeg:Path
    private var online:OnlineArtwork?=null
    private var onlineMonitor:CoroutineScope?=null
    private var amllCover:AmllCoverPublisher?=null
    private data class VideoSource(val path:Path,val forceSquare:Boolean)
    private data class Source(val song:String?=null,val path:Path?=null,
        val names:List<String> = listOf("square_animated_artwork.mp4","","","",""),val reflection:Boolean=true,val forceSquare:Boolean=true)
    private var latestSource by mutableStateOf(Source())
    private class Stream(val decoder:NativeVideo,val frame:MutableState<NativeVideo.Frame?>,var users:Int){
        var idleGeneration=0L
        val picture=derivedStateOf(structuralEqualityPolicy()){frame.value?.picture}
    }
    private data class Session(val source:Source,val fallback:Stream?,val bindings:Bindings)
    private class Slot(val song:String,var video:VideoSource?=null,var stream:Stream?=null,var resolved:Boolean=false,var seen:Long=0,var videoDrawn:Boolean=false)
    private val origins=CoverOrigins()
    private val nativeAspect=java.util.Collections.synchronizedMap(java.util.WeakHashMap<Any,VideoSource>())
    private var bootstrap:NativeCoverBootstrap?=null
    private var verifiedCoverRevision by mutableIntStateOf(0)
    private val painterBindings=java.util.Collections.synchronizedMap(java.util.IdentityHashMap<Any,Bindings>())
    private inner class Bindings {
        var session:Session?=null
        val slots=java.util.IdentityHashMap<Any,Slot>()
        var logged=false
        var frameLogged=false
        fun close(){
            slots.forEach{(painter,slot)->
                if(painterBindings[painter]===this)painterBindings.remove(painter)
                slot.video?.let{video->slot.stream?.let{release(video,it)}}
            }
            slots.clear();session=null
        }
        fun prune(){
            val cutoff=System.nanoTime()-3_000_000_000L
            val iterator=slots.entries.iterator()
            while(iterator.hasNext()){
                val entry=iterator.next();val slot=entry.value
                if(slot.seen<cutoff){
                    if(painterBindings[entry.key]===this)painterBindings.remove(entry.key)
                    slot.video?.let{video->slot.stream?.let{release(video,it)}};iterator.remove()
                }
            }
        }
    }
    private data class CoverHandoff(val song:String,val video:VideoSource,val generation:Int,val artwork:IntArray)
    private var coverHandoff:CoverHandoff?=null
    private val handoffAttempts=java.util.WeakHashMap<Any,CoverHandoff>()
    private val activeCoverDraw=ThreadLocal<Session?>()
    private val reflectionFrames=ThreadLocal<java.util.IdentityHashMap<Any,NativeVideo.Frame>?>()
    private val streams=mutableStateMapOf<VideoSource,Stream>()
    @Synchronized private fun acquire(video:VideoSource):Stream {
        streams[video]?.let{it.users++;return it}
        val state=mutableStateOf<NativeVideo.Frame?>(null)
        val decoder=NativeVideo(ffmpeg,video.path,{state.value=it},::diagnostic,video.forceSquare)
        decoder.setLoopPause(pauseLoops)
        decoder.setPlaybackSpeed(playbackSpeed)
        val stream=Stream(decoder,state,1);streams[video]=stream;decoder.prepare();return stream
    }
    @Synchronized private fun release(video:VideoSource,stream:Stream){
        if(streams[video]!==stream)return
        if(--stream.users!=0)return
        val generation=++stream.idleGeneration
        // A native cover can unmount before its replacement painter attaches.
        java.util.concurrent.CompletableFuture.delayedExecutor(3,java.util.concurrent.TimeUnit.SECONDS).execute{
            expireStream(video,stream,generation)
        }
    }
    @Synchronized private fun expireStream(video:VideoSource,stream:Stream,generation:Long){
        if(streams[video]===stream&&stream.users==0&&stream.idleGeneration==generation){
            streams.remove(video)
            stream.decoder.close()
        }
    }
    @Synchronized private fun updateLoopPause(value:Boolean){
        if(pauseLoops==value)return
        pauseLoops=value
        streams.values.forEach{it.decoder.setLoopPause(value)}
    }
    @Synchronized private fun updatePlaybackSpeed(value:Double){
        if(playbackSpeed==value)return
        playbackSpeed=value
        streams.values.forEach{it.decoder.setPlaybackSpeed(value)}
    }
    private fun diagnostic(message:String){
        PluginLog.write(pluginContext.pluginPath,message)
    }
    override fun start(){
        diagnostic("Persistent user log: ${PluginLog.userPath()}")
        diagnostic("Starting plugin on Salt Player ${pluginContext.spwVersion}; compatibility determined by native API features")
        check(WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)&&WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)){"Grant Class transform and Library read"}
        var root=Paths.get(pluginContext.pluginPath);if(!Files.isDirectory(root))root=root.parent
        ffmpeg=runCatching{DecoderExecutable.resolve(root)}.onFailure{diagnostic("FFmpeg discovery failed: ${it.stackTraceToString()}")}.getOrThrow()
        val coverTarget=runCatching{HostCoverTarget.resolve(javaClass.classLoader)}.onFailure{diagnostic("Cover target discovery failed: ${it.stackTraceToString()}")}.getOrThrow()
        val nativeMethods=runCatching{HostMethods.resolve()}.onFailure{diagnostic("Native API discovery failed: ${it.stackTraceToString()}")}.getOrThrow()
        diagnostic("Resolved native methods: $nativeMethods")
        diagnostic("Native cover target: ${coverTarget.owner()}.${coverTarget.method()} in ${coverTarget.caller()}; decoder=$ffmpeg")
        settings=WorkshopApi.manager.createConfigManager().getConfig()
        latestSource=Source(forceSquare=settings?.get(CoverVideoAspect.SETTING,true)?:true)
        updatePlaybackSpeed(VideoSpeed.parse(settings?.get("video_speed","1.0")?:"1.0"))
        val artworkCache=OnlineArtwork.cacheDirectory(settings,root)
        online=OnlineArtwork(artworkCache,ffmpeg,java.util.function.Consumer<String>{diagnostic(it)})
        bootstrap=NativeCoverBootstrap(origins,java.util.function.Supplier<String?>{WorkshopApi.playback.getCurrentMediaItem()?.path},java.util.function.Consumer<String>{diagnostic(it)},Runnable{verifiedCoverRevision++})
        enabled=true;diagnostic("Starting native image-painter renderer: host owns small/large cover transitions")
        try{
            // Capture the actual decoder request, not a later playback-state snapshot.
            handles+=WorkshopApi.hookRegistrar.hookMethod(
                className=nativeMethods.readImage().declaringClass.name,methodName=nativeMethods.readImage().name,
                parameterTypes=nativeMethods.readImage().parameterTypes.map{it.name}
            ){
                after{call->
                    if(enabled&&call.throwable==null){
                        origins.record(HostCoverBridge.imageSource(call.result),call.args[0] as? String)
                    }
                }
            }
            // The host discards the bitmap after making its mipmap shader. Carry
            // provenance onto that shader before it is attached to a native painter.
            handles+=WorkshopApi.hookRegistrar.hookMethod(
                className=nativeMethods.makeShader().declaringClass.name,methodName=nativeMethods.makeShader().name,
                parameterTypes=nativeMethods.makeShader().parameterTypes.map{it.name}
            ){
                after{call->if(enabled&&call.throwable==null)origins.propagate(call.thisObject,call.result)}
            }
            handles+=WorkshopApi.hookRegistrar.replaceComposable(
                className=coverTarget.owner(),methodName=coverTarget.method(),inClass=coverTarget.caller(),
                parameterTypes=listOf("androidx.compose.ui.Modifier","kotlin.jvm.functions.Function3")
            ){call->CoverScope(call)}
            handles+=WorkshopApi.hookRegistrar.hookMethod(
                className=nativeMethods.painterDraw().declaringClass.name,methodName=nativeMethods.painterDraw().name,
                parameterTypes=nativeMethods.painterDraw().parameterTypes.map{it.name}
            ){
                before{call->
                    if(!enabled)return@before
                    val painter=call.thisObject?:return@before
                    val active=activeCoverDraw.get()
                    val context=painterBindings[painter]?.session?:active
                    if(context!=null){
                        val binding=context.bindings
                        if(!binding.logged){binding.logged=true;diagnostic("Native cover painter draw intercepted")}
                        val slot=binding.slots[painter]?:active?.let{bindPainter(painter,it)}?:return@before
                        slot.seen=System.nanoTime()
                        val source=context.source
                        resolveStream(slot,source)
                        // Never borrow another song's frame while this decoder warms up.
                        val frame=reflectionFrames.get()?.get(painter)?:slot.stream?.frame?.value
                        if(frame!=null){
                            if(!slot.videoDrawn){
                                slot.videoDrawn=true
                                rememberHandoff(painter,slot,source)
                                diagnostic("Video frame drawn inside native painter: ${slot.song}")
                            }
                            (call.args[0] as DrawScope).drawVideoPicture(frame,usesNativeAspect(painter,slot),
                            call.args[2] as Float,call.args[3] as ColorFilter?)
                            slot.stream?.decoder?.presented()
                            call.setResult(null)
                        }
                    }
                }
            }
            runCatching{
                val target=HostCoverTarget.resolvePicture(javaClass.classLoader,coverTarget)
                handles+=WorkshopApi.hookRegistrar.hookMethod(target.intrinsic().declaringClass.name,target.intrinsic().name,emptyList()){
                    before{call->
                        if(!enabled)return@before
                        val source=latestSource
                        if(source.forceSquare)return@before
                        val painter=call.thisObject?:return@before
                        val song=origins.song(HostCoverBridge.painterSource(painter))
                        val video=if(CoverOrigins.sameSong(song,source.song))source.path?.let{VideoSource(it,false)}
                            else nativeAspect[painter]
                        if(video==null||!target.inCover())return@before
                        val picture=streams[video]?.picture?.value
                        if(picture!=null&&picture!=NativeVideo.Picture.FULL){
                            nativeAspect[painter]=video
                            call.setResult(Size(picture.width().toFloat(),picture.height().toFloat()).packedValue)
                        }
                    }
                }
            }.onFailure{diagnostic("Native video aspect layout unavailable: $it")}
            diagnostic("Native image painter registered; no video overlay or bounding-box redraw")
            val publisher=runCatching{AmllCoverPublisher(::diagnostic)}
                .onFailure{diagnostic("AMLL cover integration unavailable: $it")}.getOrNull()
            amllCover=publisher
            // Resolve artwork and publish to AMLL independently of the native cover UI.
            onlineMonitor=CoroutineScope(SupervisorJob()+Dispatchers.IO).also{scope->scope.launch{
                var previous=""
                var requestedSquare:CoverVideoAspect.Source?=null
                var squareJob:Deferred<Path?>?=null
                while(isActive&&enabled){
                    runCatching{
                        val config=settings;config?.reload()
                        val allow=config?.get("online_artwork",true)?:true
                        online?.setEnabled(allow)
                        val media=WorkshopApi.playback.getCurrentMediaItem()
                        val names=(1..5).map{index->config?.get("video_filename_$index",if(index==1)"square_animated_artwork.mp4" else "")?:""}
                        val local=media?.path?.let{SongVideoPath.find(it,names)}
                        val artist=if(media?.albumArtist.isNullOrBlank())media?.artist else media?.albumArtist
                        val status="Online artwork monitor: enabled=$allow; song=${media?.path}; artist=$artist; album=${media?.album}; local=$local"
                        if(status!=previous){previous=status;diagnostic(status)}
                        val video=local ?: online?.lookup(artist,media?.album)
                        val shareWithAmll=config?.get("amll_animated_cover",true)?:true
                        val share=video.takeIf{shareWithAmll&&publisher?.isActive()==true}
                        val forceSquare=config?.get(CoverVideoAspect.SETTING,true)?:true
                        val square=share?.takeIf{forceSquare}?.let{CoverVideoAspect.Source.read(it)}
                        if(square!=requestedSquare){
                            squareJob?.cancel()
                            requestedSquare=square
                            squareJob=square?.let{input->async{
                                try {
                                    runInterruptible { CoverVideoAspect.forAmll(ffmpeg,artworkCache.resolve("square"),input) }
                                } catch(cancelled:CancellationException){
                                    throw cancelled
                                } catch(error:Exception){
                                    diagnostic("AMLL square cover preparation failed: $error")
                                    null
                                }
                            }}
                        }
                        val ready=if(forceSquare) squareJob?.takeIf{it.isCompleted}?.await() else share
                        publisher?.update(media?.id,media?.path,ready)
                    }.onFailure{diagnostic("Online artwork monitor failed: $it")}
                    delay(1000)
                }
            }}
        }catch(error:Throwable){diagnostic("Plugin startup/hooks failed: ${error.stackTraceToString()}");enabled=false;onlineMonitor?.cancel();onlineMonitor=null;amllCover?.close();amllCover=null;bootstrap?.close();bootstrap=null;online?.close();online=null;handles.forEach{it.unhook()};handles.clear();throw error}
    }
    @Composable private fun CoverScope(call:UiHookCall){
        val source by produceState(latestSource){
            var last:String?=null
            while(isActive&&enabled){
                value=withContext(Dispatchers.IO){runCatching{
                    val media=WorkshopApi.playback.getCurrentMediaItem()
                    val song=media?.path
                    val config=settings;config?.reload()
                    updateLoopPause(config?.get("loop_pause",true)?:true)
                    updatePlaybackSpeed(VideoSpeed.parse(config?.get("video_speed","1.0")?:"1.0"))
                    val names=(1..5).map{index->config?.get("video_filename_$index",if(index==1)"square_animated_artwork.mp4" else "") ?: if(index==1)"square_animated_artwork.mp4" else ""}
                    val allowOnline=config?.get("online_artwork",true)?:true
                    online?.setEnabled(allowOnline)
                    val local=song?.let{SongVideoPath.find(it,names)}
                    val artist=if(media?.albumArtist.isNullOrBlank())media?.artist else media?.albumArtist
                    val path=local ?: online?.lookup(artist,media?.album)
                    val status="song=$song; video=$path"
                    if(last!=status){last=status;diagnostic(status)}
                    Source(song,path,names,config?.get("video_reflection",true)?:true,
                        config?.get(CoverVideoAspect.SETTING,true)?:true).also{latestSource=it}
                }.onFailure{diagnostic("Lookup failed: $it")}.getOrDefault(latestSource)}
                delay(100)
            }
        }
        // Prewarm the current decoder; painters only render their own streams.
        var displayed by remember{mutableStateOf<Pair<VideoSource,Stream>?>(null)}
        val video=source.path?.let{VideoSource(it,source.forceSquare)}
        LaunchedEffect(video){
            if(video==null){displayed?.let{release(it.first,it.second)};displayed=null}
            else{
                val next=acquire(video);var adopted=false
                try{
                    while(enabled&&next.frame.value==null)delay(16)
                    if(enabled){val previous=displayed;displayed=video to next;adopted=true;previous?.let{release(it.first,it.second)}}
                }finally{if(!adopted)release(video,next)}
            }
        }
        DisposableEffect(Unit){onDispose{displayed?.let{release(it.first,it.second)};displayed=null}}
        val bindings=remember{Bindings()}
        DisposableEffect(bindings){onDispose{bindings.close()}}
        val session=remember(source,displayed){Session(source,displayed?.second,bindings)}
        bindings.session=session
        val original=call.argument<Modifier?>(0)?:Modifier
        HostCoverBridge.draw(call.arguments,original.composed{NativePaintingContext(session)},currentComposer)
    }
    @Composable private fun NativePaintingContext(session:Session):Modifier {
        val presented=remember{arrayOfNulls<NativeVideo.Frame>(1)}
        val seenCoverRevision=remember{intArrayOf(0)}
        val reflectionReady by remember(session.fallback){
            derivedStateOf{
                val picture=session.fallback?.frame?.value?.picture
                picture!=null&&picture!=NativeVideo.Picture.FULL
            }
        }
        val reflectionFade=remember(session.source.song){Animatable(0f)}
        LaunchedEffect(reflectionFade,reflectionReady,session.source.reflection){
            if(reflectionReady&&session.source.reflection)reflectionFade.animateTo(1f,tween(durationMillis=180))
            else reflectionFade.snapTo(0f)
        }
        var coordinates by remember{mutableStateOf<LayoutCoordinates?>(null)}
        return Modifier.onGloballyPositioned{
            coordinates=it
            if(registerPainters(it,session))HostCoverBridge.invalidateImages(it)
        }.drawWithContent{
            val previousCover=activeCoverDraw.get()
            activeCoverDraw.set(session)
            try{
                // Native graphics layers may cache the initial still. Observe video
                // frames here and invalidate only the cover's image layer caches.
                val videoFrame=session.fallback?.frame?.value
                val root=coordinates
                val revision=verifiedCoverRevision
                val newPainter=root!=null&&root.isAttached&&registerPainters(root,session)
                if(root!=null&&root.isAttached&&(newPainter||seenCoverRevision[0]!=revision||videoFrame!=null&&videoFrame!==presented[0])){
                    seenCoverRevision[0]=revision
                    if(!session.bindings.frameLogged){session.bindings.frameLogged=true;diagnostic("Root observed live video frame; refreshing image layers")}
                    presented[0]=videoFrame;HostCoverBridge.invalidateImages(root)
                }
                val covers=root?.takeIf{it.isAttached}?.let{HostCoverBridge.coverImages(it)}
                    .orEmpty().filter{it.coordinates().isAttached}
                val hideReflection=!session.source.reflection&&(session.source.path!=null||session.fallback!=null)
                if(root==null||covers.isEmpty()){
                    drawContent()
                }else{
                    val layers=covers.map{cover->
                        val image=cover.coordinates()
                        val slot=session.bindings.slots[cover.painter()]
                        if(slot!=null)resolveStream(slot,session.source)
                        val frame=slot?.stream?.frame?.value
                        val picture=frame?.picture
                        val fitted=if(picture!=null&&picture!=NativeVideo.Picture.FULL&&!usesNativeAspect(cover.painter(),slot))
                            fittedPictureBounds(picture,image.size.width.toFloat(),image.size.height.toFloat()) else null
                        CoverLayer(image,cover.painter(),slot?.song,frame,fitted)
                    }
                    if(layers.any{it.fitted!=null}){
                        drawAspectLayers(root,layers,session.source.reflection,session.source.song,reflectionFade.value)
                    }else if(hideReflection){
                        val bottom=layers.maxOf{root.localBoundingBoxOf(it.image,false).bottom}
                        val canvas=drawContext.canvas
                        canvas.save()
                        try{canvas.clipRect(0f,0f,size.width,bottom);drawContent()}
                        finally{canvas.restore()}
                    }else drawContent()
                }
            }finally{
                if(previousCover==null)activeCoverDraw.remove() else activeCoverDraw.set(previousCover)
                session.bindings.prune()
            }
        }
    }
    private fun usesNativeAspect(painter:Any,slot:Slot?):Boolean =
        slot?.video?.let{nativeAspect[painter]==it}==true

    private data class CoverLayer(
        val image:LayoutCoordinates,val painter:Any,val song:String?,val frame:NativeVideo.Frame?,val fitted:Rect?
    )

    private fun androidx.compose.ui.graphics.drawscope.ContentDrawScope.drawAspectLayers(
        root:LayoutCoordinates,layers:List<CoverLayer>,showVideoReflection:Boolean,currentSong:String?,reflectionOpacity:Float
    ){
        // Both the outgoing and incoming cover can be drawn in the same shared transition.
        val current=layers.filter{CoverOrigins.sameSong(it.song,currentSong)}
            .maxByOrNull{it.image.size.let{size->size.width.toLong()*size.height}}
        val outline=DrawPath()
        var reflectionMatrix:Matrix?=null
        layers.forEach{layer->
            val matrix=Matrix()
            root.transformFrom(layer.image,matrix)
            if(layer===current)reflectionMatrix=matrix
            val width=layer.image.size.width.toFloat()
            val height=layer.image.size.height.toFloat()
            // Keep the host's mirror only while its own (unfitted) cover is current.
            val nativeReflection=layer===current&&layer.fitted==null&&(layer.frame==null||showVideoReflection)
            val bounds=layer.fitted?:Rect(0f,0f,width,if(nativeReflection)height*2f else height)
            val mask=DrawPath().apply{
                if(layer.fitted==null)addRect(bounds)
                else addRoundRect(androidx.compose.ui.geometry.RoundRect(bounds,
                    androidx.compose.ui.geometry.CornerRadius(minOf(bounds.width,bounds.height)*.035f)))
                transform(matrix)
            }
            outline.addPath(mask)
        }
        val canvas=drawContext.canvas
        val frames=java.util.IdentityHashMap<Any,NativeVideo.Frame>()
        layers.forEach{layer->
            val painter=layer.painter
            val frame=layer.frame
            if(frame!=null)frames[painter]=frame
        }
        val previous=reflectionFrames.get()
        canvas.save()
        try{
            reflectionFrames.set(frames)
            canvas.clipPath(outline)
            drawContent()
        }finally{
            if(previous==null)reflectionFrames.remove() else reflectionFrames.set(previous)
            canvas.restore()
        }
        if(!showVideoReflection||reflectionOpacity<=0f||current?.fitted==null)return
        val matrix=reflectionMatrix?:return
        val frame=current.frame?:return
        canvas.save()
        try{
            canvas.clipPath(outline,ClipOp.Difference)
            canvas.concat(matrix)
            drawFittedVideoReflection(frame,current.image.size.width.toFloat(),current.image.size.height.toFloat(),reflectionOpacity)
        }finally{canvas.restore()}
    }

    private fun resolveStream(slot:Slot,source:Source){
        // Resolve the painter's own song, even if playback already moved on.
        val ownPath=if(CoverOrigins.sameSong(slot.song,source.song))source.path else if(slot.resolved)slot.video?.path else SongVideoPath.find(slot.song,source.names)
        val ownVideo=ownPath?.let{VideoSource(it,source.forceSquare)}
        if(!slot.resolved||slot.video!=ownVideo){
            slot.video?.let{video->slot.stream?.let{release(video,it)}}
            slot.video=ownVideo;slot.stream=ownVideo?.let{acquire(it)};slot.resolved=true
            diagnostic("Painter source bound: ${slot.song} -> ${ownPath}")
        }
    }
    private fun registerPainters(root:LayoutCoordinates,session:Session):Boolean{
        var changed=false
        for(painter in HostCoverBridge.painters(root)){
            val existing=session.bindings.slots[painter]
            val slot=existing?:bindPainter(painter,session)?:continue
            slot.seen=System.nanoTime()
            if(existing==null)changed=true
        }
        return changed
    }

    private fun rememberHandoff(painter:Any,slot:Slot,source:Source){
        val video=slot.video?:return
        if(!CoverOrigins.sameSong(slot.song,source.song)||!CoverOrigins.sameSong(slot.song,origins.song(HostCoverBridge.painterSource(painter))))return
        val generation=runCatching{HostMethods.artworkGeneration()}.getOrNull()?:return
        val previous=coverHandoff
        if(previous?.generation==generation&&previous.video==video&&CoverOrigins.sameSong(previous.song,slot.song))return
        val artwork=runCatching{NativeCoverBootstrap.handoffSample(painter)}.getOrNull()?:return
        coverHandoff=CoverHandoff(slot.song,video,generation,artwork)
        handoffAttempts.clear()
    }

    private fun handoffSong(painter:Any,source:Source):String?{
        val handoff=coverHandoff?:return null
        val path=source.path?:return null
        if(handoff.video!=VideoSource(path,source.forceSquare)||!CoverOrigins.sameSong(handoff.song,source.song))return null
        if(handoffAttempts.put(painter,handoff)===handoff)return null
        val current=WorkshopApi.playback.getCurrentMediaItem()?.path
        if(!CoverOrigins.sameSong(handoff.song,current)||runCatching{HostMethods.artworkGeneration()}.getOrNull()!=handoff.generation)return null
        if(streams[handoff.video]?.frame?.value==null)return null
        val artwork=runCatching{NativeCoverBootstrap.handoffSample(painter)}.getOrNull()
        return handoff.song.takeIf{NativeCoverBootstrap.sameHandoffArtwork(handoff.artwork,artwork)}
    }

    private fun bindPainter(painter:Any,session:Session):Slot?{
        val binding=session.bindings
        val previous=painterBindings[painter]
        // Only reuse a binding for the same painter or a verified image origin.
        val slot=binding.slots[painter]?:previous?.slots?.remove(painter)?:run{
            val song=origins.song(HostCoverBridge.painterSource(painter))?:handoffSong(painter,session.source)
            if(song==null){
                if(session.source.path!=null)bootstrap?.offer(painter,session.source.song)
                return null
            }
            Slot(song)
        }
        binding.slots[painter]=slot
        painterBindings[painter]=binding
        return slot
    }
    @Synchronized override fun stop(){
        enabled=false;onlineMonitor?.cancel();onlineMonitor=null;amllCover?.close();amllCover=null;bootstrap?.close();bootstrap=null;online?.close();online=null;handles.reversed().forEach{it.unhook()};handles.clear()
        streams.values.forEach{it.decoder.close()};streams.clear();painterBindings.clear();coverHandoff=null;handoffAttempts.clear();nativeAspect.clear();origins.clear();settings=null
    }
}

/** Keep the measured picture ratio while the host interpolates the cover's bounds. */
internal fun pictureDestination(picture:NativeVideo.Picture,width:Float,height:Float):Rect?{
    if(width<=0f||height<=0f)return null
    val scale=minOf(width/picture.width(),height/picture.height())
    val fittedWidth=picture.width()*scale
    val fittedHeight=picture.height()*scale
    val left=(width-fittedWidth)/2f
    val top=(height-fittedHeight)/2f
    return Rect(left,top,left+fittedWidth,top+fittedHeight)
}

private fun DrawScope.drawVideoPicture(frame:NativeVideo.Frame,nativeLayout:Boolean,alpha:Float,colorFilter:ColorFilter?){
    val picture=frame.picture
    if(nativeLayout&&picture!=null&&picture!=NativeVideo.Picture.FULL){
        val bounds=pictureDestination(picture,size.width,size.height)?:return
        drawImage(frame.bitmap,srcOffset=IntOffset(picture.left(),picture.top()),
            srcSize=IntSize(picture.width(),picture.height()),
            dstOffset=IntOffset(bounds.left.roundToInt(),bounds.top.roundToInt()),
            dstSize=IntSize(bounds.width.roundToInt(),bounds.height.roundToInt()),
            alpha=alpha,colorFilter=colorFilter,filterQuality=FilterQuality.High)
    }else drawNativeVideoFrame(frame.bitmap,alpha,colorFilter)
}

/** Native cover layers own clipping and corner shape; only replace the pixels. */
internal fun DrawScope.drawNativeVideoFrame(bitmap:ImageBitmap,alpha:Float=1f,colorFilter:ColorFilter?=null){
    val edge=minOf(size.width,size.height).roundToInt()
    if(edge<=0)return
    drawImage(bitmap,alpha=alpha,colorFilter=colorFilter,
        dstOffset=IntOffset(((size.width-edge)/2).roundToInt(),((size.height-edge)/2).roundToInt()),
        dstSize=IntSize(edge,edge),filterQuality=FilterQuality.High)
}
/** Map FFmpeg's picture within the centered square used by the native painter. */
internal fun fittedPictureBounds(picture:NativeVideo.Picture,coverWidth:Float,coverHeight:Float):Rect?{
    val edge=minOf(coverWidth,coverHeight).roundToInt()
    if(edge<=0)return null
    val scale=edge.toFloat()/NativeVideo.SIZE
    val left=((coverWidth-edge)/2).roundToInt()+picture.left()*scale
    val top=((coverHeight-edge)/2).roundToInt()+picture.top()*scale
    return Rect(left,top,left+picture.width()*scale,top+picture.height()*scale)
}

internal fun DrawScope.drawFittedVideoReflection(frame:NativeVideo.Frame,coverWidth:Float,coverHeight:Float) =
    drawFittedVideoReflection(frame,coverWidth,coverHeight,1f)

private fun DrawScope.drawFittedVideoReflection(frame:NativeVideo.Frame,coverWidth:Float,coverHeight:Float,opacity:Float){
    val picture=frame.picture?:return
    val bounds=fittedPictureBounds(picture,coverWidth,coverHeight)?:return
    val canvas=drawContext.canvas
    canvas.save()
    try{
        canvas.translate(bounds.left,bounds.top)
        drawVideoReflection(frame.bitmap,bounds.width,bounds.height,minOf(bounds.width,bounds.height)*.035f,0f,picture,opacity,true)
    }finally{canvas.restore()}
}

/** Mirror the live frame below the cover and fade it out in an isolated layer. */
internal fun DrawScope.drawVideoReflection(bitmap:ImageBitmap,width:Float,height:Float,radius:Float,gap:Float) =
    drawVideoReflection(bitmap,width,height,radius,gap,NativeVideo.Picture.FULL)

private fun DrawScope.drawVideoReflection(
    bitmap:ImageBitmap,width:Float,height:Float,radius:Float,gap:Float,picture:NativeVideo.Picture,
    opacity:Float=1f,softEdges:Boolean=false
){
    drawCoverReflection(width,height,radius,gap,opacity,softEdges){
        drawImage(bitmap,srcOffset=IntOffset(picture.left(),picture.top()),
            srcSize=IntSize(picture.width(),picture.height()),
            dstSize=IntSize(width.roundToInt(),height.roundToInt()),filterQuality=FilterQuality.High)
    }
}

private fun DrawScope.drawCoverReflection(
    width:Float,height:Float,radius:Float,gap:Float,opacity:Float,softEdges:Boolean,drawArtwork:()->Unit
){
    if(width<=0f||height<=0f)return
    val top=height+gap
    val reflectionHeight=height*.45f
    val bounds=Rect(0f,top,width,top+reflectionHeight)
    val canvas=drawContext.canvas
    canvas.save()
    try {
        canvas.clipRect(bounds)
        canvas.saveLayer(bounds,Paint().apply{alpha=.24f*opacity})
        try {
            canvas.save()
            try {
                canvas.translate(0f,2f*height+gap)
                canvas.scale(1f,-1f)
                val clip=DrawPath().apply{addRoundRect(androidx.compose.ui.geometry.RoundRect(Rect(0f,0f,width,height),androidx.compose.ui.geometry.CornerRadius(radius)))}
                canvas.clipPath(clip,ClipOp.Intersect)
                drawArtwork()
            } finally {canvas.restore()}
            val gradient=if(softEdges)
                Brush.verticalGradient(0f to Color.Black.copy(alpha=.5f),.14f to Color.Black,
                    1f to Color.Transparent,startY=top,endY=top+reflectionHeight)
            else Brush.verticalGradient(listOf(Color.Black,Color.Transparent),startY=top,endY=top+reflectionHeight)
            drawRect(gradient,topLeft=Offset(0f,top),size=Size(width,reflectionHeight),blendMode=BlendMode.DstIn)
            if(softEdges){
                val sides=Brush.horizontalGradient(0f to Color.Transparent,.07f to Color.Black,
                    .93f to Color.Black,1f to Color.Transparent,startX=0f,endX=width)
                drawRect(sides,topLeft=Offset(0f,top),size=Size(width,reflectionHeight),blendMode=BlendMode.DstIn)
            }
        } finally {canvas.restore()}
    } finally {canvas.restore()}
}













