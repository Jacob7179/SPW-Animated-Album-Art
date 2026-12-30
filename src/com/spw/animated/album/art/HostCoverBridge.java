package com.spw.animated.album.art;
import androidx.compose.runtime.Composer;
import androidx.compose.ui.Modifier;
import androidx.compose.ui.layout.LayoutCoordinates;
import androidx.compose.ui.node.LayoutNode;
import androidx.compose.ui.node.NodeCoordinator;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import java.util.List;

/** Call the original cover from a different call site, outside the registered UI replacement. */
public final class HostCoverBridge {
    private static final ClassValue<java.util.Optional<java.lang.reflect.Field>> painterField=new ClassValue<>(){
        protected java.util.Optional<java.lang.reflect.Field> computeValue(Class<?> type){
            if(!androidx.compose.ui.node.ModifierNodeElement.class.isAssignableFrom(type))return java.util.Optional.empty();
            try{return java.util.Optional.of(HostMethods.instanceField(type,androidx.compose.ui.graphics.painter.Painter.class));}
            catch(IllegalStateException unavailable){return java.util.Optional.empty();}
        }
    };
    @SuppressWarnings("unchecked")
    public static void draw(List<Object> args, Modifier modifier, Composer composer) {
        HostCoverTarget.draw(new Object[]{modifier,args.get(1),composer,0,0});
    }
/** The decoder and mipmap painter share these exact native resource identities. */
    public static Object imageSource(Object result) {
        if(result instanceof androidx.compose.ui.graphics.ImageBitmap image)
            return androidx.compose.ui.graphics.SkiaImageAsset_skikoKt.asSkiaBitmap(image);
        return null;
    }
    private static final java.util.Map<Object,Object> layerSources=
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    static volatile java.lang.reflect.Field layerField;
    static void linkLayer(Object wrapper,Object inner){
        Object shader=painterSource(inner);
        if(wrapper!=null&&shader instanceof org.jetbrains.skia.Shader)layerSources.put(wrapper,shader);
    }
    static void clearLayers(){layerSources.clear();layerField=null;}
    public static Object painterSource(Object painter) {
        Object key=painter;
        var layer=layerField;
        if(layer!=null&&layer.getDeclaringClass().isInstance(painter)){
            try{key=layer.get(painter);}catch(IllegalAccessException ignored){return null;}
        }
        Object linked=layerSources.get(key);
        if(linked!=null)return linked;
        if(painter==null)return null;
        // Salt Player's MipmapCoverPainter holds its immutable Shader, not the Bitmap.
        // Shader ownership is captured when Bitmap.makeShader returns.
        for(Class<?> type=painter.getClass();type!=null;type=type.getSuperclass()) {
            for(java.lang.reflect.Field field:type.getDeclaredFields()) {
                if(java.lang.reflect.Modifier.isStatic(field.getModifiers()))continue;
                if(field.getType()==org.jetbrains.skia.Shader.class) {
                    try {field.setAccessible(true);return field.get(painter);}
                    catch(IllegalAccessException | RuntimeException ignored){}
                }
                if(field.getType()==androidx.compose.ui.graphics.ImageBitmap.class) {
                    try {field.setAccessible(true);return imageSource(field.get(painter));}
                    catch(IllegalAccessException | RuntimeException ignored){}
                }
            }
        }
        return null;
    }
    public record CoverImage(LayoutCoordinates coordinates, Object painter) {}

    public static List<CoverImage> coverImages(LayoutCoordinates root) {
        if(!(root instanceof NodeCoordinator coordinator))return List.of();
        var images=new java.util.ArrayList<CoverImage>();
        collectCoverImages(coordinator.getLayoutNode(),images);
        return images;
    }

    private static void collectCoverImages(LayoutNode node,List<CoverImage> images) {
        if(!node.isAttached())return;
        var painters=new java.util.ArrayList<Object>(1);
        collectNodePainters(node,painters);
        if(painters.size()==1&&painters.getFirst()!=null)
            images.add(new CoverImage(node.getCoordinates(),painters.getFirst()));
        for(LayoutNode child:children(node))collectCoverImages(child,images);
    }
    public static java.util.List<Object> painters(LayoutCoordinates root) {
        java.util.List<Object> result=new java.util.ArrayList<>();
        if(root instanceof NodeCoordinator coordinator)collectPainters(coordinator.getLayoutNode(),result);
        return result;
    }
    /** Resolve Compose's internal child accessor at runtime: its JVM suffix changes across builds. */
    private static final ClassValue<java.util.Optional<java.lang.reflect.Method>> childrenAccessor = new ClassValue<>() {
        @Override protected java.util.Optional<java.lang.reflect.Method> computeValue(Class<?> type) {
            for (String name : new String[]{"getChildren$ui", "getChildren$org_jetbrains_compose_ui_ui", "getChildren"}) {
                for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                    try {
                        java.lang.reflect.Method method = current.getDeclaredMethod(name);
                        if (java.util.List.class.isAssignableFrom(method.getReturnType())) {
                            method.setAccessible(true);
                            return java.util.Optional.of(method);
                        }
                    } catch (NoSuchMethodException | RuntimeException ignored) { }
                }
            }
            // Unknown suffix: only accept a zero-argument List-returning children getter.
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                for (java.lang.reflect.Method method : current.getDeclaredMethods()) {
                    if (method.getParameterCount() == 0 && method.getName().startsWith("getChildren$")
                            && java.util.List.class.isAssignableFrom(method.getReturnType())) {
                        try { method.setAccessible(true); return java.util.Optional.of(method); }
                        catch (RuntimeException ignored) { }
                    }
                }
            }
            return java.util.Optional.empty();
        }
    };
    private static java.util.List<LayoutNode> children(LayoutNode node) {
        try {
            var accessor = childrenAccessor.get(node.getClass());
            if (accessor.isEmpty()) return java.util.List.of();
            Object value = accessor.get().invoke(node);
            if (!(value instanceof java.util.List<?> list)) return java.util.List.of();
            java.util.List<LayoutNode> result = new java.util.ArrayList<>();
            for (Object child : list) if (child instanceof LayoutNode layoutNode) result.add(layoutNode);
            return result;
        } catch (ReflectiveOperationException | RuntimeException ignored) {
            return java.util.List.of();
        }
    }
    private static void collectPainters(LayoutNode node,java.util.List<Object> result){
        if(!node.isAttached())return;
        collectNodePainters(node,result);
        for(LayoutNode child:children(node))collectPainters(child,result);
    }
    private static void collectNodePainters(LayoutNode node,java.util.List<Object> result) {
        node.getModifier().any(element->{
            if(painterField.get(element.getClass()).isPresent()){
                try{
                    result.add(painterField.get(element.getClass()).orElseThrow().get(element));
                }catch(ReflectiveOperationException | RuntimeException ignored){}
            }
            return false;
        });
    }
    public static void invalidateImages(LayoutCoordinates root) {
        if(root instanceof NodeCoordinator coordinator)invalidateImages(coordinator.getLayoutNode());
    }
    private static final ClassValue<java.util.Optional<java.lang.reflect.Method>> innerCoordinatorAccessor = new ClassValue<>() {
        @Override protected java.util.Optional<java.lang.reflect.Method> computeValue(Class<?> type) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                for (java.lang.reflect.Method method : current.getDeclaredMethods()) {
                    String name = method.getName();
                    if (method.getParameterCount() == 0
                            && (name.equals("getInnerCoordinator") || name.startsWith("getInnerCoordinator$"))
                            && NodeCoordinator.class.isAssignableFrom(method.getReturnType())) {
                        try { method.setAccessible(true); return java.util.Optional.of(method); }
                        catch (RuntimeException ignored) { }
                    }
                }
            }
            return java.util.Optional.empty();
        }
    };
    private static void invalidateImageLayer(LayoutNode node) {
        try {
            var accessor = innerCoordinatorAccessor.get(node.getClass());
            if (accessor.isPresent() && accessor.get().invoke(node) instanceof NodeCoordinator coordinator) {
                coordinator.invalidateLayer();
            } else if (node.getCoordinates() instanceof NodeCoordinator coordinator) {
                coordinator.invalidateLayer();
            }
        } catch (ReflectiveOperationException | RuntimeException ignored) { }
    }
    private static void invalidateImages(LayoutNode node) {
        if(!node.isAttached())return;
        if(node.getModifier().any(element->painterField.get(element.getClass()).isPresent()))
            invalidateImageLayer(node);
        for(LayoutNode child:children(node))invalidateImages(child);
    }

}





