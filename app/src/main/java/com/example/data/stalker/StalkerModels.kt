package com.example.data.stalker

enum class StalkerMediaType(val apiType: String, val label: String) {
    ITV("itv", "Live TV"),
    VOD("vod", "Movies"),
    SERIES("series", "Shows")
}

enum class StalkerItemKind {
    CHANNEL,
    MOVIE,
    SHOW,
    FOLDER,
    EPISODE,
    CATEGORY
}

enum class StbDeviceProfile(
    val model: String,
    val userAgent: String,
    val xUserAgent: String,
    val hwVersion: String,
    val imageVersion: String,
    val apiSignature: String,
    val imageDescription: String,
    val vendor: String = "Infomir",
    val hardwareVersionLabel: String = "Default / automatic",
    val firmware: String = "Generic"
) {
    MAG420(
        model = "MAG420",
        userAgent = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG420 stbapp ver: 7 rev: 572 Safari/533.3",
        xUserAgent = "Model: MAG420; Link: WiFi",
        hwVersion = "1.7-BD-00",
        imageVersion = "220",
        apiSignature = "263",
        imageDescription = "ImageDescription: 2.20.05-420-Generic; ImageDate: Thu Nov 19 15:24:10 EET 2020; PORTAL version: 5.5.0; API Version: JS API version: 343; STB API version: 146; Firmware: Generic; Vendor: Infomir; Player Engine version: 0x58c",
        vendor = "Infomir",
        hardwareVersionLabel = "Default / automatic",
        firmware = "Generic"
    ),
    MAG424(
        model = "MAG424",
        userAgent = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG424 stbapp ver: 7 rev: 572 Safari/533.3",
        xUserAgent = "Model: MAG424; Link: WiFi",
        hwVersion = "1.7-BD-00",
        imageVersion = "220",
        apiSignature = "263",
        imageDescription = "ImageDescription: 2.20.05-424; ImageDate: Thu Nov 19 15:24:10 EET 2020; PORTAL version: 5.5.0; API Version: JS API version: 343; STB API version: 146; Player Engine version: 0x58c"
    ),
    MAG322(
        model = "MAG322",
        userAgent = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG322 stbapp ver: 4 rev: 2721 Safari/533.3",
        xUserAgent = "Model: MAG322; Link: WiFi",
        hwVersion = "1.16-BD-00",
        imageVersion = "218",
        apiSignature = "263",
        imageDescription = "ImageDescription: 0.2.18-r23-pub-322; ImageDate: Tue Oct 16 14:30:22 EEST 2018; PORTAL version: 5.5.0; API Version: JS API version: 343; STB API version: 146; Player Engine version: 0x566"
    ),
    MAG254(
        model = "MAG254",
        userAgent = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 4 rev: 2721 Mobile Safari/533.3",
        xUserAgent = "Model: MAG254; Link: WiFi",
        hwVersion = "1.11-BD-00",
        imageVersion = "218",
        apiSignature = "262",
        imageDescription = "ImageDescription: 0.2.18-r23-pub-254; ImageDate: Tue Oct 16 14:30:22 EEST 2018; PORTAL version: 5.5.0; API Version: JS API version: 328; STB API version: 134; Player Engine version: 0x566"
    ),
    MAG250(
        model = "MAG250",
        userAgent = "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG200 stbapp ver: 2 rev: 250 Safari/533.3",
        xUserAgent = "Model: MAG250; Link: WiFi",
        hwVersion = "1.7-BD-00",
        imageVersion = "216",
        apiSignature = "262",
        imageDescription = "ImageDescription: 0.2.18-r14-pub-250; ImageDate: Fri May 20 16:40:28 EEST 2016; PORTAL version: 5.1.0; API Version: JS API version: 328; STB API version: 134; Player Engine version: 0x506"
    );

    companion object {
        const val DEFAULT_MODEL = "MAG420"

        fun resolve(rawModel: String?): StbDeviceProfile {
            val clean = rawModel?.trim()?.uppercase()?.replace(" ", "")?.replace("-", "").orEmpty()
            return values().firstOrNull { it.model.equals(clean, ignoreCase = true) } ?: MAG420
        }

        fun fallbackOrder(preferredModel: String?): List<StbDeviceProfile> {
            val primary = resolve(preferredModel)
            return listOf(primary) + values().filter { it != primary }
        }
    }
}

data class StalkerPortal(
    val id: String,
    val name: String,
    val portalUrl: String,
    val endpointUrl: String?,
    val macAddress: String,
    val serialNumber: String,
    val deviceId: String,
    val lastToken: String?,
    val createdAt: Long = System.currentTimeMillis(),
    val stbModel: String = StbDeviceProfile.DEFAULT_MODEL,
    val expirationDate: String? = null
)

data class StalkerCategory(
    val id: String,
    val title: String,
    val alias: String = "",
    val censored: Boolean = false,
    val mediaType: StalkerMediaType,
    val isAllCategory: Boolean = false,
    var isFavorite: Boolean = false
)

data class StalkerMediaItem(
    val id: String,
    val portalId: String,
    val mediaType: StalkerMediaType,
    val kind: StalkerItemKind,
    val name: String,
    val cmd: String,
    val parentCmd: String = "",
    val logoUrl: String? = null,
    val categoryId: String = "",
    val year: String = "",
    val rating: String = "",
    val description: String = "",
    val movieId: String = "",
    val seasonId: String = "",
    val seriesNumbers: List<Int> = emptyList(),
    val seriesNumber: Int = 0,
    val hasFiles: Boolean = false,
    val streamId: String = "",
    val containerExtension: String = "",
    val subtitleUrl: String? = null,
    var isFavorite: Boolean = false
)

data class StalkerPageResult(
    val items: List<StalkerMediaItem>,
    val totalItems: Int,
    val page: Int,
    val hasMore: Boolean
)

data class StalkerFavorite(
    val id: String,
    val portalId: String,
    val portalName: String,
    val mediaType: StalkerMediaType,
    val itemKind: StalkerItemKind,
    val itemId: String,
    val categoryId: String,
    val parentId: String,
    val name: String,
    val cmd: String,
    val parentCmd: String,
    val seriesNumber: Int,
    val logoUrl: String?,
    val createdAt: Long,
    val colorKey: String? = null
) {
    val isNavigableContainer: Boolean
        get() = itemKind == StalkerItemKind.FOLDER || itemKind == StalkerItemKind.SHOW
}

data class StalkerPlaybackContext(
    val portalId: String,
    val portalName: String,
    val portalUrl: String,
    val endpointUrl: String?,
    val macAddress: String,
    val serialNumber: String,
    val deviceId: String,
    val lastToken: String?,
    val itemId: String,
    val itemName: String,
    val cmd: String,
    val parentCmd: String = "",
    val streamId: String = "",
    val containerExtension: String = "",
    val mediaType: StalkerMediaType = StalkerMediaType.ITV,
    val watchdogTimeoutSec: Int = 25,
    val stbModel: String = StbDeviceProfile.DEFAULT_MODEL,
    val proxySessionId: String? = null,
    val upstreamUrl: String? = null,
    val itemKind: StalkerItemKind = if (mediaType == StalkerMediaType.ITV) StalkerItemKind.CHANNEL else StalkerItemKind.MOVIE,
    val categoryId: String = "",
    val movieId: String = "",
    val seasonId: String = "",
    val seriesNumber: Int = 0
) {
    fun toPortal(): StalkerPortal = StalkerPortal(
        id = portalId,
        name = portalName,
        portalUrl = portalUrl,
        endpointUrl = endpointUrl,
        macAddress = macAddress,
        serialNumber = serialNumber,
        deviceId = deviceId,
        lastToken = lastToken,
        stbModel = StbDeviceProfile.resolve(stbModel).model
    )

    fun toMediaItem(): StalkerMediaItem = StalkerMediaItem(
        id = itemId,
        portalId = portalId,
        mediaType = mediaType,
        kind = itemKind,
        name = itemName,
        cmd = cmd,
        parentCmd = parentCmd,
        categoryId = categoryId,
        movieId = movieId,
        seasonId = seasonId,
        seriesNumber = seriesNumber,
        streamId = streamId,
        containerExtension = containerExtension
    )

    fun toJsonString(): String {
        return org.json.JSONObject().apply {
            put("portalId", portalId)
            put("portalName", portalName)
            put("portalUrl", portalUrl)
            put("endpointUrl", endpointUrl ?: "")
            put("macAddress", macAddress)
            put("serialNumber", serialNumber)
            put("deviceId", deviceId)
            put("lastToken", lastToken ?: "")
            put("itemId", itemId)
            put("itemName", itemName)
            put("cmd", cmd)
            put("parentCmd", parentCmd)
            put("streamId", streamId)
            put("containerExtension", containerExtension)
            put("mediaType", mediaType.apiType)
            put("itemKind", itemKind.name)
            put("categoryId", categoryId)
            put("movieId", movieId)
            put("seasonId", seasonId)
            put("seriesNumber", seriesNumber)
            put("watchdogTimeoutSec", watchdogTimeoutSec)
            put("stbModel", StbDeviceProfile.resolve(stbModel).model)
            if (!proxySessionId.isNullOrBlank()) {
                put("proxySessionId", proxySessionId)
            }
            if (!upstreamUrl.isNullOrBlank()) {
                put("upstreamUrl", upstreamUrl)
            }
        }.toString()
    }

    companion object {
        fun from(
            portal: StalkerPortal,
            item: StalkerMediaItem,
            watchdogTimeoutSec: Int = 25,
            proxySessionId: String? = null,
            upstreamUrl: String? = null
        ): StalkerPlaybackContext {
            return StalkerPlaybackContext(
                portalId = portal.id,
                portalName = portal.name,
                portalUrl = portal.portalUrl,
                endpointUrl = portal.endpointUrl,
                macAddress = portal.macAddress,
                serialNumber = portal.serialNumber,
                deviceId = portal.deviceId,
                lastToken = portal.lastToken,
                itemId = item.id,
                itemName = item.name,
                cmd = item.cmd,
                parentCmd = item.parentCmd,
                streamId = item.streamId,
                containerExtension = item.containerExtension,
                mediaType = item.mediaType,
                watchdogTimeoutSec = watchdogTimeoutSec,
                stbModel = StbDeviceProfile.resolve(portal.stbModel).model,
                proxySessionId = proxySessionId,
                upstreamUrl = upstreamUrl,
                itemKind = item.kind,
                categoryId = item.categoryId,
                movieId = item.movieId,
                seasonId = item.seasonId,
                seriesNumber = item.seriesNumber
            )
        }

        fun fromJsonString(raw: String?): StalkerPlaybackContext? {
            if (raw.isNullOrBlank()) return null
            return try {
                val obj = org.json.JSONObject(raw)
                val portalId = obj.optString("portalId").trim()
                val portalUrl = obj.optString("portalUrl").trim()
                val mac = obj.optString("macAddress").trim()
                if (portalId.isEmpty() || portalUrl.isEmpty() || mac.isEmpty()) return null
                val typeStr = obj.optString("mediaType", StalkerMediaType.ITV.apiType)
                val type = StalkerMediaType.values().firstOrNull { it.apiType == typeStr } ?: StalkerMediaType.ITV
                val defaultKind = if (type == StalkerMediaType.ITV) StalkerItemKind.CHANNEL else StalkerItemKind.MOVIE
                val kindStr = obj.optString("itemKind", "").trim()
                val kind = StalkerItemKind.values().firstOrNull { it.name == kindStr } ?: defaultKind
                StalkerPlaybackContext(
                    portalId = portalId,
                    portalName = obj.optString("portalName", ""),
                    portalUrl = portalUrl,
                    endpointUrl = obj.optString("endpointUrl").takeIf { it.isNotBlank() },
                    macAddress = mac,
                    serialNumber = obj.optString("serialNumber", ""),
                    deviceId = obj.optString("deviceId", ""),
                    lastToken = obj.optString("lastToken").takeIf { it.isNotBlank() },
                    itemId = obj.optString("itemId", ""),
                    itemName = obj.optString("itemName", ""),
                    cmd = obj.optString("cmd", ""),
                    parentCmd = obj.optString("parentCmd", ""),
                    streamId = obj.optString("streamId", ""),
                    containerExtension = obj.optString("containerExtension", ""),
                    mediaType = type,
                    watchdogTimeoutSec = obj.optInt("watchdogTimeoutSec", 25).coerceIn(10, 120),
                    stbModel = StbDeviceProfile.resolve(obj.optString("stbModel")).model,
                    proxySessionId = obj.optString("proxySessionId").takeIf { it.isNotBlank() },
                    upstreamUrl = obj.optString("upstreamUrl").takeIf { it.isNotBlank() },
                    itemKind = kind,
                    categoryId = obj.optString("categoryId", ""),
                    movieId = obj.optString("movieId", ""),
                    seasonId = obj.optString("seasonId", ""),
                    seriesNumber = obj.optInt("seriesNumber", 0)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

