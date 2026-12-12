package com.spw.animated.album.art;
import java.lang.classfile.*;
import java.lang.constant.*;
import java.nio.file.*;
import java.util.*;
public class PlatformCompatibilityTest {
    static byte[] cover(String owner,String method,int calls){
        return ClassFile.of().build(ClassDesc.of(owner),c->c.withMethodBody(method,MethodTypeDesc.ofDescriptor(HostCoverTarget.DESCRIPTOR),ClassFile.ACC_PUBLIC|ClassFile.ACC_STATIC,b->{
            b.ldc(HostCoverTarget.COVER+"96)").pop();
            for(int i=0;i<calls;i++)b.aload(4).aconst_null().aload(5).iconst_0().iconst_0()
                .invokestatic(ClassDesc.of(HostCoverTarget.LAYOUT_OWNER.replace('/','.')),
                    HostCoverTarget.LAYOUT_METHOD,MethodTypeDesc.ofDescriptor(HostCoverTarget.LAYOUT_DESCRIPTOR));
            b.return_();
        }));
    }
    static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    public static void main(String[] args)throws Exception{
        for(String tag:List.of("windows","linux","renamed")){
            String site="fixture."+tag+".Cover",method="different_"+tag;
            var found=HostCoverTarget.inspectClasses(List.of(cover(site,method,1)));
            check(found.owner().equals("androidx.compose.animation.SharedTransitionScopeKt")
                &&found.method().equals("SharedTransitionLayout")&&found.caller().equals(site),"Expected the native cover's inner layout");
            try{HostCoverTarget.inspectClasses(List.of(cover(site,method,2)));throw new AssertionError("Ambiguous call accepted");}
            catch(java.io.IOException expected){}
        }
        if(args.length>0){
            var nativeTarget=HostCoverTarget.inspect(Path.of(args[0]));
            check(nativeTarget.method().equals("SharedTransitionLayout"),"Expected a layout hook inside FullScreenCover");
            HostCoverTarget.resolve(PlatformCompatibilityTest.class.getClassLoader());
            System.out.println("PASS actual Windows host discovery and reflective native signature resolution");
        }
        Path root=Files.createTempDirectory("decoder-platform-");Path bin=Files.createDirectories(root.resolve("bin"));
        Path windows=Files.writeString(bin.resolve("ffmpeg.exe"),"fixture");
        check(DecoderExecutable.resolve(root,"Windows 11","",null).equals(windows),"Windows bundled decoder missing");
        try{DecoderExecutable.resolve(root,"Linux","",null);throw new AssertionError("Linux selected Windows ffmpeg.exe");}
        catch(IllegalStateException expected){}
        Path system=Files.createDirectories(root.resolve("system"));Path nativeBinary=Files.writeString(system.resolve("ffmpeg"),"fixture");nativeBinary.toFile().setExecutable(true);
        check(DecoderExecutable.resolve(root,"Linux",Path.of("").toAbsolutePath().relativize(system.toAbsolutePath()).toString(),null,p->true).equals(nativeBinary.toAbsolutePath()),"Linux PATH lookup failed");
        check(DecoderExecutable.resolve(root,"Linux","",nativeBinary.toString(),p->true).equals(nativeBinary.toAbsolutePath()),"Explicit native decoder path failed");
        try{DecoderExecutable.resolve(root,"Linux","",windows.toString(),p->true);throw new AssertionError("Linux override accepted .exe");}
        catch(IllegalStateException expected){}
        System.out.println("PASS renamed OS cover fixtures, ambiguous-call rejection, Windows decoder, Linux PATH/override and .exe rejection");
    }
}


