// 根构建文件。AGP 9.x 内置 Kotlin 支持，禁止 apply org.jetbrains.kotlin.android（见 AGENTS.md §5）
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.compose) apply false
}