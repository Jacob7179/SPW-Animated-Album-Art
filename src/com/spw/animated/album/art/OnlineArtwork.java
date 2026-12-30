package com.spw.animated.album.art;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import kotlinx.serialization.json.*;

/** Album-scoped cache. Polling never performs network or starts a process on the UI thread. */
public final class OnlineArtwork implements AutoCloseable {
    record Album(String artist,String album) {
        String key(){return normalize(artist).length()+":"+normalize(artist)+":"+normalize(album);}
    }
    record Match(String artist,String album,String url) {}
    interface Search { Match find(Album album) throws Exception; }
    interface Download { void save(String url,Path output) throws Exception; }
    private final Path cache,ffmpeg;
    private final Consumer<String> log;
    private final Search search;
    private final Download download;
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"AnimatedCover-online");t.setDaemon(true);return t;});
    private final Map<String,Future<?>> pending=new HashMap<>();
    private final Map<String,Long> retries=new HashMap<>();
    private volatile boolean enabled,closed;
    private volatile long generation;
    private volatile Process process;
    private String metadataWarning="";
    public OnlineArtwork(Path cache,Path ffmpeg,Consumer<String> log){
        this.cache=cache;this.ffmpeg=ffmpeg;this.log=log;
        this.search=this::search;this.download=this::download;
    }
    OnlineArtwork(Path cache,Search search,Download download){
        this.cache=cache;this.ffmpeg=null;this.log=System.err::println;this.search=search;this.download=download;
    }
    public static Path cacheDirectory(Object config,Path pluginRoot){
        try{
            Object path=HostMethods.method(Class.forName("com.xuncorp.spw.workshop.api.config.ConfigHelper"),Path.class,false).invoke(config);
            if(path instanceof Path p)return p.toAbsolutePath().getParent().resolve("cache/animated-artwork");
        }catch(ReflectiveOperationException | RuntimeException ignored){}
        return pluginRoot.resolve("cache/animated-artwork");
    }
    public synchronized void setEnabled(boolean value){
        if(enabled==value||closed)return;
        enabled=value;generation++;
        log.accept("Online artwork "+(value?"enabled":"disabled")+"; cache="+cache);
        if(!value){
            pending.values().forEach(f->f.cancel(true));pending.clear();
            Process p=process;if(p!=null)p.destroyForcibly();
        }
    }
    /** Returns only this album's completed cache entry. Starts at most one job per album. */
    public synchronized Path lookup(String artist,String album){
        if(closed)return null;
        if(artist==null||album==null||artist.isBlank()||album.isBlank()){
            String warning="Online artwork skipped: missing artist/album; artist="+artist+"; album="+album;
            if(!warning.equals(metadataWarning)){metadataWarning=warning;log.accept(warning);}return null;
        }
        metadataWarning="";
        Album request=new Album(artist.trim(),album.trim());String key=request.key();
        Path file=cache.resolve("seek-v1-"+hash(key)+".mp4");
        try{
            if(Files.isRegularFile(file)&&Files.size(file)>32)return file;
            if(enabled&&Files.isRegularFile(file))Files.delete(file);
        }catch(IOException ignored){}
        if(!enabled)return null;
        if(pending.containsKey(key)||retries.getOrDefault(key,0L)>System.currentTimeMillis())return null;
        long token=generation;
        // FutureTask is registered before execution, avoiding completion/registration races.
        FutureTask<Void> job=new FutureTask<>(()->{fetch(request,key,file,token);return null;});
        pending.put(key,job);worker.execute(job);return null;
    }
    private boolean active(long token){return enabled&&!closed&&generation==token&&!Thread.currentThread().isInterrupted();}
    private void fetch(Album album,String key,Path file,long token){
        Path temp=null;long retry=Duration.ofMinutes(10).toMillis();
        try{
            if(!active(token))return;
            log.accept("Online artwork searching: "+album.artist()+" / "+album.album());
            Match found=search.find(album);
            if(!active(token))return;
            if(found!=null&&!matches(album,found))log.accept("Online artwork metadata mismatch: returned artist="+found.artist()+"; album="+found.album());
            if(found!=null&&found.url().isBlank())log.accept("Online artwork response has no square URL");
            if(found==null||found.url().isBlank()||!matches(album,found)) {log.accept("Online artwork no matching square video: "+album.artist()+" / "+album.album());retry=Duration.ofHours(24).toMillis();return;}
            if(!appleVideoUrl(found.url()))throw new IOException("Unrecognized artwork video host");
            Files.createDirectories(cache);temp=Files.createTempFile(cache,"download-",".mp4");
            log.accept("Online artwork downloading: "+album.artist()+" / "+album.album());
            download.save(found.url(),temp);
            if(!active(token))return;
            if(Files.size(temp)<=32)throw new IOException("Empty artwork download");
            synchronized(this){
                if(!active(token))return;
                try{Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);}
                catch(AtomicMoveNotSupportedException ex){Files.move(temp,file,StandardCopyOption.REPLACE_EXISTING);}
            }
            log.accept("Online artwork cached for "+album.artist()+" / "+album.album());
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        catch(Exception error){if(active(token))log.accept("Online artwork unavailable: "+error.getClass().getSimpleName()+": "+error.getMessage()+"; retry in 10 minutes");}
        finally{
            if(temp!=null)try{Files.deleteIfExists(temp);}catch(IOException ignored){}
            synchronized(this){if(generation==token){pending.remove(key);retries.put(key,System.currentTimeMillis()+retry);}}
        }
    }
    static String normalize(String value){
        return Normalizer.normalize(value==null?"":value,Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
    }
    static boolean matches(Album requested,Match found){
        return !normalize(requested.artist()).isEmpty()&&!normalize(requested.album()).isEmpty()
            &&(normalize(requested.artist()).equals(normalize(found.artist()))
                || (artistAlias(requested.artist())!=null&&normalize(artistAlias(requested.artist())).equals(normalize(found.artist()))))
            &&normalize(requested.album()).equals(normalize(found.album()));
    }
    static boolean appleVideoUrl(String value){
        try{URI uri=URI.create(value);String host=uri.getHost();
            return "https".equalsIgnoreCase(uri.getScheme())&&host!=null&&uri.getUserInfo()==null
                &&(host.endsWith(".apple.com")||host.endsWith(".mzstatic.com"));
        }catch(RuntimeException ex){return false;}
    }
    private static String hash(String value){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}
        catch(Exception impossible){throw new IllegalStateException(impossible);}
    }
    static Match parse(String json){
        if(!(Json.Default.parseToJsonElement(json) instanceof JsonObject obj))return null;
        return new Match(field(obj,"artist"),field(obj,"album"),field(obj,"url"));
    }
    private static String field(JsonObject obj,String key){
        JsonElement element=obj.get(key);
        return element instanceof JsonPrimitive p&&p.isString()?p.getContent():"";
    }
    private Match search(Album album) throws Exception {
        Match result=searchExact(album);
        if(result!=null&&!result.url().isBlank()&&matches(album,result))return result;
        String alias=artistAlias(album.artist());
        if(alias==null)return result;
        log.accept("Online artwork retry with artist alias: "+alias);
        Match alternative=searchExact(new Album(alias,album.album()));
        return alternative!=null?alternative:result;
    }
    static String artistAlias(String artist){
        return switch(normalize(artist)){
            case "officialhigedandism" -> "Official髭男dism";
            case "official髭男dism" -> "OFFICIAL HIGE DANDISM";
            default -> null;
        };
    }
    private Match searchExact(Album album) throws Exception {
        URI uri=URI.create("https://artwork.m8tec.top/api/v1/artwork/search?artist="+
            URLEncoder.encode(album.artist(),StandardCharsets.UTF_8)+"&album="+URLEncoder.encode(album.album(),StandardCharsets.UTF_8));
        HttpURLConnection connection=(HttpURLConnection)uri.toURL().openConnection();
        connection.setConnectTimeout(10000);connection.setReadTimeout(25000);
        connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept","application/json");
        connection.setRequestProperty("User-Agent","SPW-Animated-Album-Art/");
        try{
            int status=connection.getResponseCode();
            if(status==404){log.accept("Online artwork service HTTP 404: "+album.artist()+" / "+album.album());return null;}
            if(status!=200)throw new IOException("Artwork service HTTP "+status);
            try(InputStream body=connection.getInputStream()){
                byte[] bytes=body.readNBytes(262145);
                if(bytes.length>262144)throw new IOException("Artwork response too large");
                return parse(new String(bytes,StandardCharsets.UTF_8));
            }
        }finally{connection.disconnect();}
    }
    // Prefer a moderate SDR H.264 variant, rather than whichever stream FFmpeg picks first.
    static String variant(String text,String base){
        String[] lines=text.split("\\R");String best=null;long score=Long.MAX_VALUE;
        var resolution=java.util.regex.Pattern.compile("RESOLUTION=(\\d+)x(\\d+)");
        for(int i=0;i+1<lines.length;i++){
            String line=lines[i];
            if(!line.startsWith("#EXT-X-STREAM-INF:")||!line.contains("avc1")||line.contains("VIDEO-RANGE=PQ")||line.contains("VIDEO-RANGE=HLG"))continue;
            var match=resolution.matcher(line);if(!match.find())continue;
            int width=Integer.parseInt(match.group(1)),height=Integer.parseInt(match.group(2));
            if(width!=height||width>1080)continue;
            String next=lines[i+1].trim();if(next.isEmpty()||next.startsWith("#"))continue;
            String url=URI.create(base).resolve(next).toString();if(!appleVideoUrl(url))continue;
            long distance=Math.abs(width-720);if(distance<score){best=url;score=distance;}
        }
        return best;
    }
    // Apple often describes one complete MP4 using consecutive HLS byte ranges.
    // Reading that MP4 once avoids repeated-range responses corrupting later fragments.
    static String singleFile(String text,String base){
        if(!text.contains("#EXT-X-ENDLIST")||text.contains("#EXT-X-KEY:"))return null;
        var map=java.util.regex.Pattern.compile("#EXT-X-MAP:URI=\"([^\"]+)\",BYTERANGE=\"(\\d+)@0\"").matcher(text);
        if(!map.find())return null;
        String target=URI.create(base).resolve(map.group(1)).toString();
        if(!appleVideoUrl(target))return null;
        long expected=Long.parseLong(map.group(2));boolean ranged=false,found=false;
        for(String line:text.split("\\R")){
            line=line.trim();
            if(line.startsWith("#EXT-X-BYTERANGE:")){
                if(ranged)return null;
                String[] parts=line.substring(17).split("@");
                if(parts.length>2)return null;
                long size=Long.parseLong(parts[0]);
                if(size<=0||(parts.length==2&&Long.parseLong(parts[1])!=expected))return null;
                expected+=size;ranged=true;
            }else if(!line.isEmpty()&&!line.startsWith("#")){
                if(!ranged||!URI.create(base).resolve(line).toString().equals(target))return null;
                ranged=false;found=true;
            }
        }
        return found&&!ranged?target:null;
    }
    private String playlist(String url)throws Exception{
        if(!appleVideoUrl(url))throw new IOException("Unrecognized playlist host");
        HttpURLConnection connection=(HttpURLConnection)URI.create(url).toURL().openConnection();
        connection.setConnectTimeout(10000);connection.setReadTimeout(25000);connection.setInstanceFollowRedirects(false);
        try{
            int status=connection.getResponseCode();if(status!=200)throw new IOException("Artwork playlist HTTP "+status);
            try(InputStream body=connection.getInputStream()){
                byte[] bytes=body.readNBytes(524289);if(bytes.length>524288)throw new IOException("Artwork playlist too large");
                String text=new String(bytes,StandardCharsets.UTF_8);if(!text.startsWith("#EXTM3U"))throw new IOException("Invalid artwork playlist");return text;
            }
        }finally{connection.disconnect();}
    }
    private record DownloadSource(String url,String playlist) {}
    private DownloadSource downloadSource(String url)throws Exception{
        if(!URI.create(url).getPath().toLowerCase(Locale.ROOT).endsWith(".m3u8"))return new DownloadSource(url,null);
        String text=playlist(url),selected=variant(text,url);
        if(selected!=null){url=selected;text=playlist(url);}
        String direct=singleFile(text,url);
        if(direct!=null){log.accept("Online artwork: downloading complete single-file MP4");return new DownloadSource(direct,url);}
        return new DownloadSource(url,null);
    }
    private boolean linux(){return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("linux");}
    private void download(String url,Path output) throws Exception {
        DownloadSource source=downloadSource(url);
        if(linux()&&source.playlist()!=null){
            log.accept("Online artwork: Linux prefers Java HTTPS direct MP4 download");
        }
        downloadVideo(source.url(),output);
        validateVideo(output);
        if(linux())requireSeekableMp4(output);
    }
    // Reject fragmented output even when FFmpeg exits successfully.
    static void requireSeekableMp4(Path file)throws IOException{
        boolean moov=false,mdat=false;
        try(RandomAccessFile in=new RandomAccessFile(file.toFile(),"r")){
            long end=in.length();
            while(in.getFilePointer()<end){
                long start=in.getFilePointer();
                if(end-start<8)throw new IOException("Truncated MP4 box");
                long size=Integer.toUnsignedLong(in.readInt());
                int type=in.readInt();long header=8;
                if(size==1){if(end-start<16)throw new IOException("Truncated extended MP4 box");size=in.readLong();header=16;}
                else if(size==0)size=end-start;
                if(size<header||size>end-start)throw new IOException("Invalid MP4 box size");
                if(type==0x6d6f6f66)throw new IOException("Fragmented MP4 is not accepted in Linux cache");
                if(type==0x6d6f6f76)moov=true;
                if(type==0x6d646174)mdat=true;
                in.seek(start+size);
            }
        }
        if(!moov||!mdat)throw new IOException("MP4 missing movie index or media data");
    }
    private void downloadVideo(String url,Path output)throws Exception{
        if(URI.create(url).getPath().toLowerCase(Locale.ROOT).endsWith(".mp4")){
            log.accept("Online artwork: Java HTTPS MP4 download (no FFmpeg TLS dependency)");
            Path original=Files.createTempFile(cache,"original-",".mp4"),rebased=null;
            try{
                downloadMp4(url,original);
                if(linux()){
                    validateVideo(original);
                    run(linuxNormalizeCommand(ffmpeg,original,output),90);
                    try{
                        verifyTimeline(original,output);
                    }catch(IOException difference){
                        log.accept("Online artwork warning: "+difference.getMessage()+"; checking decoded video instead");
                    }
                    validateVideo(output);
                    requireSeekableMp4(output);
                    log.accept("Online artwork: Linux regular MP4 index rebuilt and decoded successfully");
                }else{
                    Path remuxSource=original;
                    rebased=Files.createTempFile(cache,"rebased-",".mp4");
                    if(FragmentedMp4.rebase(original,rebased)){
                        remuxSource=rebased;
                        log.accept("Online artwork: fragment timestamps rebased in Java; rebuilding seekable MP4 index");
                    }
                    try{
                        normalizeMp4(remuxSource,output);
                        verifyTimeline(remuxSource,output);
                        log.accept("Online artwork: seekable MP4 index rebuilt; packet timing preserved");
                    }catch(IOException incompatibleRemux){
                        log.accept("Online artwork: keeping source for playback timestamp rebasing; external seeking may be limited: "+incompatibleRemux.getMessage());
                        Files.copy(remuxSource,output,StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }finally{Files.deleteIfExists(original);if(rebased!=null)Files.deleteIfExists(rebased);}
        }else{
            log.accept("Online artwork: FFmpeg HLS download");
            run(List.of(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel","error","-xerror","-y",
                "-protocol_whitelist","https,tls,tcp,crypto","-rw_timeout","15000000","-i",url,
                "-map","0:v:0","-an","-sn","-dn","-t","120","-fs","104857600",
                "-c:v","copy","-movflags","+faststart",output.toString()),90);
        }
    }
    static List<String> validationCommand(Path ffmpeg,Path video,boolean detectFreeze){
        List<String> command=new ArrayList<>(List.of(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel",detectFreeze?"info":"error","-nostats","-xerror",
            "-i",video.toString(),"-map","0:v:0","-an","-sn","-dn"));
        if(detectFreeze)command.addAll(List.of("-vf","setpts=PTS-STARTPTS,freezedetect=n=-50dB:d=2"));
        command.addAll(List.of("-vsync","0","-c:v","rawvideo","-threads","1","-f","null","-"));
        return command;
    }
    static boolean frozenThroughout(String report){
        // A sustained near-static clip starting at the beginning is suspicious;
        // short intentional pauses or freezes later in the animation are not rejected.
        var events=java.util.regex.Pattern.compile("lavfi\\.freezedetect\\.freeze_(start|end):\\s*([-+0-9.eE]+)").matcher(report);
        Double start=null;boolean resumed=false;
        while(events.find()){
            if(events.group(1).equals("start")){if(start==null)start=Double.parseDouble(events.group(2));}
            else resumed=true;
        }
        return start!=null&&start<=0.5&&!resumed;
    }
    private void validateVideo(Path video)throws Exception{
        log.accept("Online artwork: validating original frame timing; "+video.getFileName());
        String report=run(validationCommand(ffmpeg,video,linux()),90);
        if(linux()&&frozenThroughout(report))log.accept("Online artwork warning: video is nearly static throughout; retaining decodable artwork");
    }
    // Stream-copying with FFmpeg's default timestamp rebasing also rewrites the duration.
    // Apple fMP4s can contain a 10-second clip with timestamps running from 10 to 20.
    // Do not use -xerror while correcting those timestamps: older FFmpeg may abort
    // on recoverable demux warnings. The full decoded output is still validated strictly.
    private void normalizeMp4(Path original,Path output)throws Exception{
        run(normalizeCommand(ffmpeg,original,output),90);
    }
    static List<String> linuxNormalizeCommand(Path ffmpeg,Path original,Path output){
        return List.of(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel","warning","-y",
            "-i",original.toString(),"-map","0:v:0","-an","-sn","-dn",
            "-c:v","copy","-movflags","+faststart",output.toString());
    }
    static List<String> normalizeCommand(Path ffmpeg,Path original,Path output){
        return List.of(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel","warning","-y",
            "-copyts","-start_at_zero","-copytb","1","-i",original.toString(),
            "-map","0:v:0","-an","-sn","-dn",
            "-c:v","copy","-movflags","+faststart",output.toString());
    }
    static List<String> timelineCommand(Path ffmpeg,Path video,Path report){
        return List.of(ffmpeg.toString(),"-nostdin","-hide_banner","-loglevel","error","-y",
            "-copyts","-i",video.toString(),"-map","0:v:0","-an","-sn","-dn",
            "-c:v","copy","-f","framecrc",report.toString());
    }
    private void verifyTimeline(Path original,Path output)throws Exception{
        Path before=Files.createTempFile(cache,"timeline-before-",".txt"),after=null;
        try{
            after=Files.createTempFile(cache,"timeline-after-",".txt");
            run(timelineCommand(ffmpeg,original,before),30);
            run(timelineCommand(ffmpeg,output,after),30);
            if(Files.size(before)>4194304||Files.size(after)>4194304)throw new IOException("Artwork timing report too large");
            if(!sameTimeline(Files.readString(before),Files.readString(after)))throw new IOException("Remux changed packet timing or contents");
        }finally{Files.deleteIfExists(before);if(after!=null)Files.deleteIfExists(after);}
    }
    private record Packet(double dts,double pts,double duration,String size,String checksum){}
    private static List<Packet> packets(String report){
        double unit=Double.NaN;List<Packet> result=new ArrayList<>();
        for(String line:report.split("\\R")){
            if(line.startsWith("#tb 0:")){
                String[] ratio=line.substring(6).trim().split("/");unit=Double.parseDouble(ratio[0])/Double.parseDouble(ratio[1]);
            }else if(!line.isBlank()&&!line.startsWith("#")){
                String[] fields=line.split(",");if(fields.length<6||!fields[0].trim().equals("0"))throw new IllegalArgumentException("Invalid packet report");
                result.add(new Packet(Long.parseLong(fields[1].trim())*unit,Long.parseLong(fields[2].trim())*unit,
                    Long.parseLong(fields[3].trim())*unit,fields[4].trim(),fields[5].trim()));
            }
        }
        if(!Double.isFinite(unit)||unit<=0||result.isEmpty())throw new IllegalArgumentException("Empty timing report");
        return result;
    }
    static boolean sameTimeline(String before,String after){
        try{
            var a=packets(before);var b=packets(after);if(a.size()!=b.size())return false;
            double shift=b.getFirst().dts()-a.getFirst().dts();
            for(int i=0;i<a.size();i++){
                Packet x=a.get(i),y=b.get(i);
                if(!x.size().equals(y.size())||!x.checksum().equals(y.checksum())
                    ||Math.abs(y.dts()-x.dts()-shift)>0.0001
                    ||Math.abs(y.pts()-x.pts()-shift)>0.0001
                    ||Math.abs(y.duration()-x.duration())>0.0001)return false;
            }
            return true;
        }catch(RuntimeException malformed){return false;}
    }
    private void downloadMp4(String url,Path output)throws Exception{
        if(!appleVideoUrl(url))throw new IOException("Unrecognized video host");
        HttpURLConnection connection=(HttpURLConnection)URI.create(url).toURL().openConnection();
        connection.setConnectTimeout(10000);connection.setReadTimeout(15000);connection.setInstanceFollowRedirects(false);
        connection.setRequestProperty("Accept","video/mp4");connection.setRequestProperty("User-Agent","SPW-Animated-Album-Art");
        try{
            int status=connection.getResponseCode();if(status!=200)throw new IOException("Artwork MP4 HTTP "+status);
            long expected=connection.getContentLengthLong();if(expected>104857600)throw new IOException("Artwork exceeds 100 MiB");
            try(InputStream input=connection.getInputStream();OutputStream sink=Files.newOutputStream(output)){
                copyMp4(input,sink,expected,()->!enabled||closed||Thread.currentThread().isInterrupted());
            }
        }finally{connection.disconnect();}
    }
    static long copyMp4(InputStream input,OutputStream output,long expected,java.util.function.BooleanSupplier cancelled)throws Exception{
        byte[] buffer=new byte[65536];long total=0,deadline=System.nanoTime()+90_000_000_000L;
        while(true){
            if(cancelled.getAsBoolean())throw new InterruptedException();
            if(System.nanoTime()>deadline)throw new IOException("Artwork MP4 download timed out");
            int count=input.read(buffer);if(count<0)break;
            total+=count;if(total>104857600)throw new IOException("Artwork exceeds 100 MiB");
            output.write(buffer,0,count);
        }
        if(total<=32||(expected>=0&&total!=expected))throw new IOException("Incomplete artwork MP4: received "+total+", expected "+expected);
        return total;
    }
    private String run(List<String> command,int seconds)throws Exception{
        if(!enabled||closed||Thread.currentThread().isInterrupted())throw new InterruptedException();
        Path errors=Files.createTempFile(cache,"ffmpeg-",".log");
        Process p;
        try{p=new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(errors.toFile()).start();}
        catch(Exception failure){Files.deleteIfExists(errors);throw failure;}
        process=p;
        if(!enabled||closed||Thread.currentThread().isInterrupted()){p.destroyForcibly();Files.deleteIfExists(errors);throw new InterruptedException();}
        try{
            if(!p.waitFor(seconds,TimeUnit.SECONDS)){throw new IOException("Artwork conversion timed out");}
            if(p.exitValue()!=0){
                String detail;
                try(InputStream input=Files.newInputStream(errors)){detail=new String(input.readNBytes(4096),StandardCharsets.UTF_8);}
                throw new IOException("FFmpeg exit "+p.exitValue()+": "+detail);
            }
            if(Files.size(errors)>4194304)throw new IOException("FFmpeg validation log too large");
            return Files.readString(errors,StandardCharsets.UTF_8);
        }finally{p.destroyForcibly();if(process==p)process=null;try{Files.deleteIfExists(errors);}catch(IOException ignored){}}
    }
    public synchronized void close(){
        setEnabled(false);closed=true;worker.shutdownNow();
    }
}



