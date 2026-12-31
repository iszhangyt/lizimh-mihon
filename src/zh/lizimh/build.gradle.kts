import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Lizimh"
    versionCode = 7
    contentWarning = ContentWarning.NSFW

    source {
        name = "栗子漫画"
        lang = "zh"
        baseUrl = "https://mh.lizimh.net"
        versionId = 1
    }
}
