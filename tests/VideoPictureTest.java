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
        }
        System.out.println("PASS native portrait painter fills its correctly proportioned host bounds");
    }
}
