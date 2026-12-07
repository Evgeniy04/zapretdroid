buildscript {
    repositories {
        if (System.getenv("ZD_CORE_ONLY") == null) google()
        mavenCentral()
        gradlePluginPortal()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21")
        if (System.getenv("ZD_CORE_ONLY") == null) classpath("com.android.tools.build:gradle:8.7.3")
    }
}
