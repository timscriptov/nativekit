package com.mcal.emoji

/** Asset paths are relative to the application's resource directory, never remote URLs. */
public data class EmojiAsset(
    public val path: String,
    public val width: Int,
    public val height: Int,
    public val bytes: Int,
    public val sha256: String,
) {
    init {
        require(path.matches(Regex("emoji/fluent-3d/[0-9a-f-]+\\.png")))
        require(width in 1..512 && height in 1..512 && bytes in 24..524288)
        require(sha256.matches(Regex("[0-9a-f]{64}")))
    }
}

public enum class EmojiCategory { FACES, ANIMALS, FOOD, GESTURES, SYMBOLS }

public data class Emoji(
    public val id: String,
    public val unicode: String,
    public val english: String,
    public val russian: String,
    public val category: EmojiCategory,
    public val keywords: List<String>,
    public val asset: EmojiAsset,
) {
    init { require(id == EmojiUnicode.codepointId(unicode)); require(english.isNotBlank() && russian.isNotBlank()) }
    public fun name(language: String): String = if (language.substringBefore('-') == "ru") russian else english
}

public data class EmojiCredit(
    public val name: String,
    public val author: String,
    public val license: String,
    public val licensePath: String,
    public val source: String,
    public val revision: String,
)

/** A static sticker references the original, transparent PNG; no GIF/Lottie decoder is required. */
public data class Sticker(public val id: String, public val emoji: Emoji) {
    public val asset: EmojiAsset get() = emoji.asset
    public fun name(language: String): String = emoji.name(language)
}

public data class StickerPack(
    public val id: String,
    public val english: String,
    public val russian: String,
    public val cover: String,
    public val stickers: List<Sticker>,
    public val credit: EmojiCredit,
) {
    init {
        require(id.matches(Regex("[a-z0-9-]{1,48}")))
        require(stickers.isNotEmpty() && stickers.map { it.id }.distinct().size == stickers.size)
        require(stickers.any { it.id == cover })
    }
    public fun name(language: String): String = if (language.substringBefore('-') == "ru") russian else english
}

/** Native hosts read bundled files; Wasm hosts read same-origin packaged assets. */
public fun interface EmojiAssetSource { public suspend fun read(path: String): ByteArray }

public class EmojiAssets(private val source: EmojiAssetSource) {
    /** Bound and inspect the PNG header before handing data to a platform image decoder. */
    public suspend fun load(asset: EmojiAsset): ByteArray {
        val data = source.read(asset.path)
        require(data.size == asset.bytes) { "Unexpected emoji asset size" }
        require(data.size >= 24 && data.copyOfRange(0, 8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))) { "Emoji asset is not PNG" }
        require(data.copyOfRange(12, 16).decodeToString() == "IHDR") { "Missing PNG dimensions" }
        fun dimension(offset: Int): Long = (0..3).fold(0L) { value, n -> (value shl 8) or (data[offset + n].toLong() and 255) }
        require(dimension(16) == asset.width.toLong() && dimension(20) == asset.height.toLong()) { "Unexpected emoji dimensions" }
        return data
    }
}
