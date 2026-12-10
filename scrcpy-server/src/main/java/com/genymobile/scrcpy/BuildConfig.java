package com.genymobile.scrcpy;

/**
 * 手写替代 AGP 9 不再自动生成的 BuildConfig。
 * Options.parse() 强校验 VERSION_NAME（doc/13 1.1d）；IO/ScreenInfo 用 DEBUG 关闭开发断言。
 */
public final class BuildConfig {
    public static final boolean DEBUG = false;
    public static final String VERSION_NAME = "2.4";

    private BuildConfig() {
        // not instantiable
    }
}
