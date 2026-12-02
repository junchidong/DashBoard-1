# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# 保留泛型、内部类与运行时可见注解，确保 R8 FullMode 下 Gson/反射/AndroidX 正常运行
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations

# 保留测速页 ViewPager2 / RecyclerView 反射字段，防止 R8 混淆导致滑动阈值失效
-keep class androidx.viewpager2.widget.ViewPager2 {
    androidx.recyclerview.widget.RecyclerView mRecyclerView;
}
-keep class androidx.recyclerview.widget.RecyclerView {
    int mTouchSlop;
}

# 保留 WebUI 枚举常量名与枚举入口，保证与 .panel_name / MMKV KV 双向匹配一致
-keep enum com.dashboard.kotlin.clashhelper.WebUI { *; }

# 保留 MMKV Native/JNI 方法与配置类
-keep class com.tencent.mmkv.** { *; }
-dontwarn com.tencent.mmkv.**

# 保留 KernelLogPage WebSocket JSON 实体类
-keep class com.dashboard.kotlin.KernelLogPage$WSLog { *; }

# 保留 Fragment 基类及子类构造（防止 R8 FullMode 将基类抽象化或裁剪 ViewPager2/NavHost 构造器）
-keep public class androidx.fragment.app.Fragment {
    public <init>();
}
-keep public class * extends androidx.fragment.app.Fragment {
    public <init>();
}
-keepclassmembers class * extends androidx.fragment.app.Fragment {
    public <init>(...);
}

# 保留 Manifest 核心组件入口
-keep class com.dashboard.kotlin.MainActivity { *; }
-keep class com.dashboard.kotlin.TileButtonService { *; }
-keep class com.dashboard.kotlin.MApplication { *; }

# 保留 libsu Shell 初始化器（通过 Shell$Builder.setInitializers 反射实例化）
-keep class * extends com.topjohnwu.superuser.Shell$Initializer {
    public <init>();
}
