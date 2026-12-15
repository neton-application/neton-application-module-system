pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

rootProject.name = "module-system"

// 框架
includeBuild(file("../neton").canonicalFile)

// 共享契约：i18n 跨域语言 reader（contract.core.UserLanguageReader / LanguageReaderRegistry）。
// contract 不依赖 system，加这一条依赖无环；admin reader 由此注册进 realm→reader registry。
includeBuild("../neton-application-contract")
