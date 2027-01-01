package com.imperialreader.data.source

open class ManhuaUsSource : MadaraSource(
    name = "ManhuaUS",
    baseUrl = "https://manhuaus.com",
    idOverride = "wp_manhuaus_com",
    nsfw = true
)
