package com.spw.animated.album.art;

import androidx.compose.ui.graphics.SkiaBackedCanvas;
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope;
import org.jetbrains.skia.Bitmap;
import org.jetbrains.skia.ImageInfo;
import org.jetbrains.skia.SurfaceProps;

public class VideoPictureTest {
    public static void main(String[] args) throws Exception {
        androidx.compose.ui.platform.ComposeUiSkikoRuntime_nonAndroidKt.registerSkikoComposeImplementation();
        int edge = NativeVideo.SIZE;
        byte[] pixels = new byte[edge * edge * 4];
        for (int y = 0; y < edge; y++) for (int x = edge / 4; x < edge * 3 / 4; x++) {
            int offset = (y * edge + x) * 4;
            pixels[offset] = (byte) 255;
            pixels[offset + 3] = (byte) 255;
        }
        var picture = NativeVideo.Picture.bounds(pixels);
        if (!new NativeVideo.Picture(128, 0, 256, 512).equals(picture))
            throw new AssertionError("Wrong visible video bounds");
        var squareSlot=MainPluginKt.coverEffectBounds(picture,400f,400f,false);
        if (squareSlot.getLeft()!=100f || squareSlot.getRight()!=300f || squareSlot.getBottom()!=400f)
            throw new AssertionError("Hover effect covers the portrait decoder margins");
        var landscape=MainPluginKt.coverEffectBounds(new NativeVideo.Picture(0,128,512,256),400f,400f,false);
        if (landscape.getTop()!=100f || landscape.getBottom()!=300f || landscape.getWidth()!=400f)
            throw new AssertionError("Hover effect covers landscape letterboxing");
        var nativeSlot=MainPluginKt.coverEffectBounds(picture,200f,400f,true);
        if (nativeSlot.getLeft()!=0f || nativeSlot.getWidth()!=200f || nativeSlot.getBottom()!=400f)
            throw new AssertionError("Native portrait cover was cropped twice");
        try (var frame = new NativeVideo.Frame(pixels,picture); var bitmap = new Bitmap()) {
            bitmap.allocPixels(ImageInfo.Companion.makeN32Premul(50,100));
            bitmap.erase(0);
            try (var canvas = new org.jetbrains.skia.Canvas(bitmap,new SurfaceProps())) {
                var scope = new CanvasDrawScope();
                var wrapper = new SkiaBackedCanvas();
                wrapper.setInternalSkiaCanvas(canvas);
                scope.getDrawParams().setCanvas(wrapper);
                long size = ((long) Float.floatToRawIntBits(50f) << 32) | (Float.floatToRawIntBits(100f) & 0xffffffffL);
                for (var method : scope.getDrawParams().getClass().getMethods())
                    if (method.getName().startsWith("setSize-")) method.invoke(scope.getDrawParams(),size);
                MainPluginKt.drawVideoPicture(scope,frame,true,1f,null);
            }
            if ((bitmap.getColor(1,90) & 255) < 240 || (bitmap.getColor(48,90) & 255) < 240)
                throw new AssertionError("Native portrait painter included transparent decoder margins");
            if ((bitmap.getColor(0,0) >>> 24) >= 240 || (bitmap.getColor(25,0) >>> 24) != 255)
                throw new AssertionError("Native portrait transition must retain rounded corners");
        }
        System.out.println("PASS native portrait painter fills its correctly proportioned host bounds");
    }
}
