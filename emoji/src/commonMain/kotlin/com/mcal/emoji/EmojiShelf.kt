package com.mcal.emoji

public data class StickerKey(public val pack: String, public val sticker: String) {
    public val value: String get() = "$pack/$sticker"
}

/** Immutable account-local preferences. A ViewModel persists these through the existing encrypted store. */
public data class EmojiShelf(
    public val recent: List<String> = emptyList(),
    public val favorites: List<String> = emptyList(),
    public val recentStickers: List<StickerKey> = emptyList(),
    public val favoriteStickers: List<StickerKey> = emptyList(),
    public val installedPacks: Set<String> = EmojiCatalog.packs.map { it.id }.toSet(),
) {
    public fun use(emoji: Emoji): EmojiShelf {
        require(EmojiCatalog.get(emoji.id) == emoji)
        return copy(recent = (listOf(emoji.id) + recent).distinct().take(48))
    }
    public fun favorite(emoji: Emoji): EmojiShelf {
        require(EmojiCatalog.get(emoji.id) == emoji)
        return copy(favorites = if (emoji.id in favorites) favorites - emoji.id else (favorites + emoji.id).distinct().take(256))
    }
    public fun install(pack: String, installed: Boolean): EmojiShelf {
        require(EmojiCatalog.pack(pack) != null)
        return if (installed) copy(installedPacks = installedPacks + pack) else copy(installedPacks = installedPacks - pack)
    }
    public fun use(key: StickerKey): EmojiShelf {
        require(key.pack in installedPacks && EmojiCatalog.sticker(key.pack, key.sticker) != null)
        return copy(recentStickers = (listOf(key) + recentStickers).distinct().take(48))
    }
    public fun favorite(key: StickerKey): EmojiShelf {
        require(EmojiCatalog.sticker(key.pack, key.sticker) != null)
        return copy(favoriteStickers = if (key in favoriteStickers) favoriteStickers - key else (favoriteStickers + key).distinct().take(256))
    }
    public fun entries(): Map<String, String> = mapOf(
        "recent" to recent.joinToString(","), "favorites" to favorites.joinToString(","),
        "stickerRecent" to recentStickers.joinToString(",") { it.value },
        "stickerFavorites" to favoriteStickers.joinToString(",") { it.value },
        "packs" to installedPacks.sorted().joinToString(","),
    )
    public companion object {
        public fun restore(entries: Map<String, String>): EmojiShelf {
            fun ids(key: String, maximum: Int) = entries[key].orEmpty().split(',').filter { EmojiCatalog.get(it) != null }.distinct().take(maximum)
            fun stickers(key: String, maximum: Int) = entries[key].orEmpty().split(',').mapNotNull { value ->
                val parts = value.split('/'); if (parts.size == 2 && EmojiCatalog.sticker(parts[0], parts[1]) != null) StickerKey(parts[0], parts[1]) else null
            }.distinct().take(maximum)
            return EmojiShelf(ids("recent", 48), ids("favorites", 256), stickers("stickerRecent", 48), stickers("stickerFavorites", 256),
                entries["packs"]?.split(',')?.filter { EmojiCatalog.pack(it) != null }?.toSet() ?: EmojiCatalog.packs.map { it.id }.toSet())
        }
    }
}
