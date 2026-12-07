-target 21
-dontwarn **
-dontnote **

-optimizationpasses 8
-overloadaggressively
-repackageclasses 'b'
-adaptresourcefilecontents META-INF/plugin.xml
-allowaccessmodification
-mergeinterfacesaggressively

# Keep annotations needed by IntelliJ Platform (@Service, @State, @Storage) and generic Signature
-keepattributes Signature,RuntimeVisibleAnnotations

# Entry points declared in META-INF/plugin.xml
-keep,allowobfuscation class io.github.alibi85.bladerunner.highlighting.RainbowBracketHighlightingPassFactory {
    public <init>();
}
-keep,allowobfuscation class io.github.alibi85.bladerunner.highlighting.KeywordBalanceHighlightingPassFactory {
    public <init>();
}
-keep,allowobfuscation class io.github.alibi85.bladerunner.listeners.BladeRunnerAppListener {
    public <init>();
}
-keep,allowobfuscation class io.github.alibi85.bladerunner.actions.ToggleBladeRunnerGlowAction {
    public <init>();
}

# IntelliJ @Service classes
-keep,allowobfuscation class io.github.alibi85.bladerunner.ui.BladeRunnerGlowService {
    public <init>();
    public void dispose();
}
-keep,allowobfuscation class io.github.alibi85.bladerunner.settings.BladeRunnerSettings {
    public <init>();
}
-keepclassmembers class io.github.alibi85.bladerunner.settings.BladeRunnerSettings {
    public io.github.alibi85.bladerunner.settings.BladeRunnerSettings$State getState();
    public void loadState(io.github.alibi85.bladerunner.settings.BladeRunnerSettings$State);
}

# IntelliJ XML-serialized @State POJO (member names MUST remain stable for blade-runner.xml)
-keep,allowobfuscation class io.github.alibi85.bladerunner.settings.BladeRunnerSettings$State {
    public <init>();
}
-keepclassmembers class io.github.alibi85.bladerunner.settings.BladeRunnerSettings$State {
    boolean enabled;
    boolean nativeP3;
    public boolean getEnabled();
    public void setEnabled(boolean);
    public boolean getNativeP3();
    public void setNativeP3(boolean);
}

# Prevent macOS Foundation/CoreGraphics bridge classes from being merged or inlined into
# cross-platform classes so Linux/Windows never load com.intellij.ui.mac.foundation.* references.
-keep,allowobfuscation class io.github.alibi85.bladerunner.render.MacEditorP3LayerManager {
    public <init>();
    public void install(...);
    public void syncAllWindows();
    public boolean isNativeP3ActiveFor(...);
    public void dispose();
}
-keep,allowobfuscation class io.github.alibi85.bladerunner.render.MacDisplayGamutDetector {
    public boolean isWideGamut(...);
    public void invalidateCache();
}

# Strip Kotlin runtime null-check boilerplate and debug-only logger calls
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNull(...);
    public static void checkNotNullExpressionValue(...);
    public static void checkExpressionValueIsNotNull(...);
    public static void checkNotNullParameter(...);
    public static void checkParameterIsNotNull(...);
    public static void checkReturnedValueIsNotNull(...);
    public static void checkFieldIsNotNull(...);
    public static void throwUninitializedPropertyAccessException(...);
}
-assumenosideeffects class com.intellij.openapi.diagnostic.Logger {
    public boolean isDebugEnabled() return false;
    public void debug(...);
}
