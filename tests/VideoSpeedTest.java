import com.spw.animated.album.art.VideoSpeed;
public class VideoSpeedTest {
 public static void main(String[] args) {
  for (String s : new String[]{"", "NaN", "Infinity", "0", "3", "bad"}) if(VideoSpeed.parse(s)!=1.0) throw new AssertionError(s);
  if(VideoSpeed.parse(null)!=1.0 || VideoSpeed.parse("0.75x")!=0.75 || VideoSpeed.parse("2×")!=2.0) throw new AssertionError("parse");
  if(VideoSpeed.intervalNanos(30,0.5)!=66666667L || VideoSpeed.intervalNanos(30,1)!=33333333L || VideoSpeed.intervalNanos(30,2)!=16666667L) throw new AssertionError("timing");
  System.out.println("PASS video speed parsing and timing");
 }
}
