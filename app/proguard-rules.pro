-repackageclasses 'o'
-allowaccessmodification

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,SourceFile,LineNumberTable

-keep class com.agy.BuildConfig { *; }
-keep class com.agy.R { *; }
-keep class com.agy.R$* { *; }

-keep public class * extends android.app.Application
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep public class * extends android.accessibilityservice.AccessibilityService
-keep public class * extends android.service.notification.NotificationListenerService
-keep public class * extends android.service.quicksettings.TileService
-keep public class * extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

-keep class com.agy.ui.AdaptiveFrameRateController$* { *; }
-keep class com.agy.ui.lifecycle.PredictiveBackHelper { *; }
-keep class com.agy.ui.lifecycle.PredictiveBackHelper$* { *; }
-keep class com.agy.ui.webview.AgyWebView$* { *; }
-keep class com.agy.theme.ImeInsetsAnimator { *; }
-keep class com.agy.theme.ImeInsetsAnimator$* { *; }
-keep class com.agy.core.CoreIpc { *; }
-keep class com.agy.core.CoreProcessSupervisor { *; }
-keep class com.agy.core.NativeProcessBridge { *; }
-keep class com.agy.gateway.handlers.WebBrowserAutomationHandler { *; }

-dontwarn moe.shizuku.**
-dontwarn android.os.WorkDuration
-dontwarn android.window.OnBackInvokedCallback
-dontwarn android.window.OnBackInvokedDispatcher
