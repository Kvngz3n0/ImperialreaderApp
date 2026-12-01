package com.imperialreader.data.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdateAssetTest {
    @Test
    fun selectsV18EvenWhenV19IsNewer() {
        val assets = JSONArray()
            .put(JSONObject().put("name", "ImperialReader-V18-latest.apk").put("created_at", "2026-01-01"))
            .put(JSONObject().put("name", "ImperialReader-V19-latest.apk").put("created_at", "2026-02-01"))
        assertEquals("ImperialReader-V18-latest.apk", findV18ApkAsset(assets, "ImperialReader-V18-latest.apk")?.getString("name"))
    }

    @Test
    fun doesNotSelectDifferentApkWhenV18IsAbsent() {
        val assets = JSONArray().put(JSONObject().put("name", "ImperialReader-V19-latest.apk"))
        assertNull(findV18ApkAsset(assets, "ImperialReader-V18-latest.apk"))
        assertNull(findV18ApkAsset(null, "ImperialReader-V18-latest.apk"))
    }
}
