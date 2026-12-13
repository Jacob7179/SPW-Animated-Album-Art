package com.spw.animated.album.art;
import java.nio.file.*;
public class LinuxArtworkValidationTest {
 public static void main(String[] args)throws Exception{
  if(!OnlineArtwork.frozenThroughout("lavfi.freezedetect.freeze_start: 0\n"))throw new AssertionError();
  if(OnlineArtwork.frozenThroughout("lavfi.freezedetect.freeze_start: 0\nlavfi.freezedetect.freeze_end: 3\n"))throw new AssertionError();
  if(OnlineArtwork.frozenThroughout("lavfi.freezedetect.freeze_start: 4\n"))throw new AssertionError();
  for(int i=1;i<args.length;i++){
   var command=OnlineArtwork.validationCommand(Path.of(args[0]),Path.of(args[i]),true);
   if(command.contains("fps=30"))throw new AssertionError();
   var process=new ProcessBuilder(command).redirectErrorStream(true).start();
   String report=new String(process.getInputStream().readAllBytes());
   if(process.waitFor()!=0)throw new AssertionError(report);
   boolean frozen=OnlineArtwork.frozenThroughout(report);
   if(frozen!=(i==1))throw new AssertionError("Unexpected freeze result: "+args[i]);
   System.out.println(args[i]+": frozen="+frozen);
  }
 }
}
