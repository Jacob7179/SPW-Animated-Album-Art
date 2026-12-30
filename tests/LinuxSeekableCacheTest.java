package com.spw.animated.album.art;
import java.nio.file.*;
public class LinuxSeekableCacheTest {
 static void run(java.util.List<String> cmd)throws Exception{
  var p=new ProcessBuilder(cmd).inheritIO().start(); if(p.waitFor()!=0)throw new AssertionError(cmd);
 }
 public static void main(String[] args)throws Exception{
  Path ffmpeg=Path.of(args[0]),original=Path.of(args[1]),out=Path.of(args[2]);
  try{OnlineArtwork.requireSeekableMp4(original);throw new AssertionError("Fragment accepted");}catch(java.io.IOException expected){System.out.println(expected.getMessage());}
  run(OnlineArtwork.linuxNormalizeCommand(ffmpeg,original,out));
  OnlineArtwork.requireSeekableMp4(out);
  Path a=Files.createTempFile("before",".crc"),b=Files.createTempFile("after",".crc");
  try{
   run(OnlineArtwork.timelineCommand(ffmpeg,original,a));run(OnlineArtwork.timelineCommand(ffmpeg,out,b));
   if(!OnlineArtwork.sameTimeline(Files.readString(a),Files.readString(b)))throw new AssertionError("Packet timing or content changed");
   System.out.println("PASS: regular MP4, original packet contents and relative timing preserved");
  }finally{Files.deleteIfExists(a);Files.deleteIfExists(b);}
 }
}
