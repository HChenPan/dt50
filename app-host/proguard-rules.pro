# scrcpy server：类名经字符串反射装配（app_process 拉起入口 + Options 参数装配），严禁 R8 改名（doc/06 #10）
-keep class com.genymobile.scrcpy.** { *; }

# libadb：SslUtils 反射加载 conscrypt provider + 内部上下文装配，保守 keep
-keep class io.github.muntashirakon.** { *; }
