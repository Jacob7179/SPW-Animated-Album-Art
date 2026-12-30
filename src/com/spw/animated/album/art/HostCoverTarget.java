package com.spw.animated.album.art;

import java.io.*;
import java.lang.classfile.*;
import java.lang.classfile.instruction.*;
import java.lang.reflect.Method;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Locate the same desktop cover function across independently obfuscated OS builds. */
public final class HostCoverTarget {
    static final String DESCRIPTOR="(Lkotlin/jvm/functions/Function0;ZZZLandroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;II)V";
    static final String COVER="com.xuncorp.voxzen.ui.player.FullScreenCover (FullScreenCover.kt:";
    static final String LAYOUT_OWNER="androidx/compose/animation/SharedTransitionScopeKt";
    static final String LAYOUT_METHOD="SharedTransitionLayout";
    static final String LAYOUT_DESCRIPTOR="(Landroidx/compose/ui/Modifier;Lkotlin/jvm/functions/Function3;Landroidx/compose/runtime/Composer;II)V";
    public record Target(String owner,String method,String caller) {}
    private static volatile Method original;
    public static Target resolve(ClassLoader loader)throws Exception{
        Class<?> anchor=Class.forName("com.xuncorp.voxzen.tag.TagParser",false,loader);
        Target target=inspect(hostArchive(anchor));
        Class<?> owner=Class.forName(target.owner(),false,anchor.getClassLoader());
        original=owner.getDeclaredMethod(target.method(),
            Class.forName("androidx.compose.ui.Modifier",false,loader),
            Class.forName("kotlin.jvm.functions.Function3",false,loader),Class.forName("androidx.compose.runtime.Composer",false,loader),int.class,int.class);
        original.setAccessible(true);return target;
    }
    private static final String PICTURE_TRACE="com.xuncorp.voxzen.ui.player.SquareCover (FullScreenCover.kt:";
    private static final String PAINTER="androidx/compose/ui/graphics/painter/Painter";
    private static final String PLAYBACK="com.xuncorp.voxzen.ui.player.rememberPlaybackCoverPainter (PlaybackCoverPainter.kt:";
    private static final String FACTORY="(Lorg/jetbrains/skia/Bitmap;Landroidx/compose/runtime/Composer;)L"+PAINTER+";";
    public record LayerTarget(Method inner,Method recordLayer,Class<?> wrapper,java.lang.reflect.Field field) {}
    public record PictureTarget(Method intrinsic,Method cover,LayerTarget layer) {
        private static final StackWalker STACK=StackWalker.getInstance();
        public boolean inCover(){
            return STACK.walk(frames->frames.anyMatch(frame->frame.getClassName().equals(cover.getDeclaringClass().getName())
                &&frame.getMethodName().equals(cover.getName())
                &&frame.getDescriptor().equals("(Landroidx/compose/ui/graphics/painter/Painter;Lkotlin/jvm/functions/Function0;Lkotlin/jvm/functions/Function0;Landroidx/compose/runtime/Composer;I)V")));
        }
    }

    public static PictureTarget resolvePicture(ClassLoader loader,Target layout)throws Exception{
        Class<?> caller=Class.forName(layout.caller(),false,loader);
        Class<?> painter=Class.forName(PAINTER.replace('/','.'),false,loader);
        Method getter=HostMethods.method(painter,long.class,false);
        Class<?> anchor=Class.forName("com.xuncorp.voxzen.tag.TagParser",false,loader);
        Path archive=hostArchive(anchor);
        List<ClassModel> models=new ArrayList<>();
        if(Files.isDirectory(archive)){
            try(var paths=Files.walk(archive)){
                for(Path path:paths.filter(p->p.toString().endsWith(".class")).toList())
                    addPictureModel(models,Files.readAllBytes(path));
            }
        }else try(ZipFile zip=new ZipFile(archive.toFile())){
            for(var entry:zip.stream().filter(e->e.getName().endsWith(".class")).toList()){
                try(InputStream input=zip.getInputStream(entry)){addPictureModel(models,input.readAllBytes());}
            }
        }
        var coverModel=models.stream().filter(m->m.thisClass().asInternalName().equals(caller.getName().replace('.','/')))
            .findFirst().orElseThrow(()->new IOException("Native cover aspect source not found"));
        var covers=coverModel.methods().stream().filter(m->hasTrace(m,PICTURE_TRACE)).toList();
        if(covers.size()!=1)throw new IOException("Native cover aspect source is ambiguous");
        var cover=caller.getDeclaredMethod(covers.getFirst().methodName().stringValue(),painter,
            Class.forName("kotlin.jvm.functions.Function0",false,loader),Class.forName("kotlin.jvm.functions.Function0",false,loader),
            Class.forName("androidx.compose.runtime.Composer",false,loader),int.class);
        var nativePainters=models.stream().filter(m->m.superclass().map(c->c.asInternalName().equals(PAINTER)).orElse(false)
            &&m.fields().stream().anyMatch(f->f.fieldType().stringValue().equals("Lorg/jetbrains/skia/Shader;"))
            &&m.methods().stream().anyMatch(method->method.methodName().stringValue().equals(getter.getName())
                &&method.methodType().stringValue().equals("()J"))).toList();
        if(nativePainters.size()!=1)throw new IOException("Native cover painter aspect getter is ambiguous");
        Class<?> nativePainter=Class.forName(nativePainters.getFirst().thisClass().asInternalName().replace('/','.'),false,loader);
        // 1.21 records the mipmap painter once into a GraphicsLayer. Follow the
        // factory call and allocation instead of relying on obfuscated class names.
        LayerTarget layer=null;
        for(var model:models)for(var method:model.methods()){
            if(!method.methodType().stringValue().equals(FACTORY)||!hasTrace(method,PLAYBACK))continue;
            var code=method.code().orElseThrow();
            var calls=code.elementStream().filter(InvokeInstruction.class::isInstance).map(InvokeInstruction.class::cast)
                .filter(i->i.opcode()==Opcode.INVOKESTATIC&&i.type().stringValue().equals(FACTORY)).toList();
            var types=code.elementStream().filter(NewObjectInstruction.class::isInstance).map(NewObjectInstruction.class::cast).toList();
            if(layer!=null||calls.size()!=1||types.size()!=1)throw new IOException("Ambiguous playback painter");
            var call=calls.getFirst();
            Class<?> wrapper=Class.forName(types.getFirst().className().asInternalName().replace('/','.'),false,loader).asSubclass(painter);
            var args=new Class<?>[]{org.jetbrains.skia.Bitmap.class,androidx.compose.runtime.Composer.class};
            var inner=Class.forName(call.owner().asInternalName().replace('/','.'),false,loader).getDeclaredMethod(call.name().stringValue(),args);
            var outer=Class.forName(model.thisClass().asInternalName().replace('/','.'),false,loader).getDeclaredMethod(method.methodName().stringValue(),args);
            var graphics=androidx.compose.ui.graphics.layer.GraphicsLayer.class;
            var record=HostMethods.method(outer.getDeclaringClass(),androidx.compose.runtime.DisposableEffectResult.class,true,
                graphics,painter,androidx.compose.runtime.DisposableEffectScope.class);
            layer=new LayerTarget(inner,record,wrapper,HostMethods.instanceField(wrapper,graphics));
        }
        return new PictureTarget((layer==null?nativePainter:layer.wrapper()).getDeclaredMethod(getter.getName()),cover,layer);
    }

    private static void addPictureModel(List<ClassModel> models,byte[] bytes){
        String ascii=new String(bytes,StandardCharsets.ISO_8859_1);
        if(ascii.contains(PLAYBACK)||ascii.contains(PICTURE_TRACE)||(ascii.contains(PAINTER)&&ascii.contains("Lorg/jetbrains/skia/Shader;")
                &&ascii.contains("getIntrinsicSize")))models.add(ClassFile.of().parse(bytes));
    }

    static Path hostArchive(Class<?> anchor)throws IOException{
        String entry=anchor.getName().replace('.','/')+".class";
        LinkedHashSet<Path> candidates=new LinkedHashSet<>();
        try{
            var domain=anchor.getProtectionDomain();
            var source=domain==null?null:domain.getCodeSource();
            addLocation(candidates,source==null?null:source.getLocation(),entry,false);
        }catch(SecurityException ignored){}
        try{addLocation(candidates,anchor.getResource("/"+entry),entry,true);}catch(SecurityException ignored){}
        for(ClassLoader loader=anchor.getClassLoader();loader!=null;loader=loader.getParent()){
            if(loader instanceof URLClassLoader urls)for(URL url:urls.getURLs())addLocation(candidates,url,entry,false);
        }
        for(String value:System.getProperty("java.class.path","").split(java.util.regex.Pattern.quote(File.pathSeparator))){
            if(value.isBlank())continue;
            try{candidates.add(Path.of(value).toAbsolutePath().normalize());}catch(InvalidPathException ignored){}
        }
        for(Path path:candidates){
            if(Files.isDirectory(path)){if(Files.isRegularFile(path.resolve(entry)))return path;}
            else if(Files.isRegularFile(path))try(ZipFile zip=new ZipFile(path.toFile())){
                if(zip.getEntry(entry)!=null)return path;
            }catch(IOException ignored){}
        }
        throw new IOException("Cannot locate Salt Player host bytecode: CodeSource/resource/classpath contain no "+entry
            +". Include the full startup log and JVM launch classpath when reporting this host loader.");
    }
    private static void addLocation(Set<Path> paths,URL url,String entry,boolean classResource){
        if(url==null)return;
        try{
            if(url.getProtocol().equals("jar")){
                var connection=(JarURLConnection)url.openConnection();connection.setUseCaches(false);
                addLocation(paths,connection.getJarFileURL(),entry,false);
            }else if(url.getProtocol().equals("file")){
                Path path=Path.of(url.toURI());
                if(classResource)for(int i=0;i<entry.split("/").length&&path!=null;i++)path=path.getParent();
                if(path!=null)paths.add(path.toAbsolutePath().normalize());
            }
        }catch(IOException|URISyntaxException|RuntimeException ignored){}
    }
    public static void draw(Object[] args){
        Method method=original;if(method==null)throw new IllegalStateException("Native cover has not been resolved");
        try{method.invoke(null,args);}
        catch(java.lang.reflect.InvocationTargetException ex){
            Throwable cause=ex.getCause();if(cause instanceof RuntimeException r)throw r;if(cause instanceof Error e)throw e;
            throw new IllegalStateException("Native cover call failed",cause);
        }catch(ReflectiveOperationException ex){throw new IllegalStateException("Cannot call native cover",ex);}
    }
    static Target inspect(Path archive)throws IOException{
        List<byte[]> candidates=new ArrayList<>();
        if(Files.isDirectory(archive)){
            try(var paths=Files.walk(archive)){
                for(Path path:paths.filter(p->p.toString().endsWith(".class")).toList())addCandidate(candidates,Files.readAllBytes(path));
            }
        }else try(ZipFile zip=new ZipFile(archive.toFile())){
            var entries=zip.entries();while(entries.hasMoreElements()){
                var entry=entries.nextElement();if(!entry.getName().endsWith(".class"))continue;
                // Only parse classes bearing a stable source trace, not every dependency.
                try(InputStream input=zip.getInputStream(entry)){addCandidate(candidates,input.readAllBytes());}
            }
        }
        return inspectClasses(candidates);
    }
    private static void addCandidate(List<byte[]> result,byte[] bytes){
        String ascii=new String(bytes,StandardCharsets.ISO_8859_1);
        if(ascii.contains(COVER))result.add(bytes);
    }
    static Target inspectClasses(List<byte[]> bytes)throws IOException{
        List<ClassModel> models=bytes.stream().map(b->ClassFile.of().parse(b)).toList();
        record Found(ClassModel owner,MethodModel method){}
        List<Found> targets=new ArrayList<>();
        for(ClassModel model:models)for(MethodModel method:model.methods()){
            if(method.methodType().stringValue().equals(DESCRIPTOR)&&hasTrace(method,COVER))targets.add(new Found(model,method));
        }
        if(targets.size()!=1)throw new IOException("Unsupported Salt Player cover ABI: expected one FullScreenCover, found "+targets.size());
        // AMLL owns the outer FloatPlaybackCover call when its rebuilt page is active.
        // Hook only the layout inside FullScreenCover, after that visibility decision.
        Found found=targets.getFirst();
        long coverCalls=found.method().code().orElseThrow().elementStream().filter(HostCoverTarget::callsLayout).count();
        long ownerCalls=found.owner().methods().stream().flatMap(method->method.code().stream())
            .flatMap(CodeModel::elementStream).filter(HostCoverTarget::callsLayout).count();
        if(coverCalls!=1||ownerCalls!=1)throw new IOException("Unsupported Salt Player cover ABI: expected one SharedTransitionLayout call in FullScreenCover");
        return new Target(LAYOUT_OWNER.replace('/','.'),LAYOUT_METHOD,found.owner().thisClass().asInternalName().replace('/','.'));
    }
    private static boolean callsLayout(CodeElement element){
        return element instanceof InvokeInstruction invoke && invoke.opcode()==Opcode.INVOKESTATIC
            && invoke.owner().asInternalName().equals(LAYOUT_OWNER)
            && invoke.name().stringValue().equals(LAYOUT_METHOD) && invoke.type().stringValue().equals(LAYOUT_DESCRIPTOR);
    }
    private static boolean hasTrace(MethodModel method,String prefix){
        if(method.code().isEmpty())return false;
        for(CodeElement element:method.code().get())if(element instanceof ConstantInstruction constant
            &&constant.constantValue() instanceof String value&&value.startsWith(prefix))return true;
        return false;
    }
}
