# app/proguard-rules.pro
# 首个入库版本（2026-10-21 / D-QTTS-r1 前置发现）：
# build.gradle.kts 一直引用此文件但文件从未入库 → :app:assembleRelease 从未成功过
# （debug 不跑 R8，掩盖了缺陷；release 首次本地可构建）。
# 原则：只保「JNI 名字绑定面 + 原生件」，业务 Kotlin 全量瘦身
# （延续既有结论：探针在 release 存活≈0，依赖 R8 对 DEBUG=false 恒定分支的剥离）。

# llama.cpp：C 侧按 mangled Java 名（Java_com_naoacrtoc_llamacpp_*）extern 绑定；
# 另有 GetMethodID 按名回调（TokenBridge.onToken）——实测 R8 把 TokenBridge 改名 f2
# 且方法改名 → NoSuchMethodError: no non-static method "Lf2;.onToken(...)"。
# 整包保留（包内仅 JNI 面，无业务）。
-keep class com.naoacrtoc.llamacpp.** { *; }

# sherpa-onnx AAR：Kotlin wrapper 持 native 指针 + external 方法，同类 extern 绑定。
# 若 AAR 自带 consumer 规则则与本条叠加，重复无害；按包保留防止 wrapper 周边类被裁。
-keep class com.k2fsa.sherpa.onnx.** { *; }

# 崩溃堆栈可读性（行号）；不含探针逻辑。
-keepattributes SourceFile,LineNumberTable
