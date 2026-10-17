# llamacpp consumer ProGuard 规则
# JNI 通过反射按类名查找 native 方法，混淆会导致 UnsatisfiedLinkError
-keep class com.naoacrtoc.llamacpp.LlamaBridge { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}