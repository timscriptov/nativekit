package com.mcal.emoji

public object EmojiCatalog {
    public val credit: EmojiCredit = EmojiCredit(
        name = "Fluent Emoji 3D", author = "Microsoft Corporation", license = "MIT",
        licensePath = "emoji/LICENSE-Fluent-Emoji.txt", source = "https://github.com/microsoft/fluentui-emoji",
        revision = "1ffb34c752ecf5d402f04cfb4b392c77f57c54bc",
    )
    public val all: List<Emoji> = builtinEmoji()
    private val byId = all.associateBy { it.id }
    private val byUnicode = all.associateBy { EmojiUnicode.lookupKey(it.unicode) }
    private fun normalize(value: String): String = value.lowercase().replace('ё', 'е').trim()
    private val terms = all.associate { e -> e.id to normalize("${e.english} ${e.russian} ${e.keywords.joinToString(" ")}") }

    public fun get(id: String): Emoji? = byId[id]
    public fun find(unicode: String): Emoji? = byUnicode[EmojiUnicode.lookupKey(unicode)]
    public fun category(category: EmojiCategory): List<Emoji> = all.filter { it.category == category }
    public fun search(query: String, category: EmojiCategory? = null, limit: Int = 60): List<Emoji> {
        require(limit in 0..512)
        if (limit == 0) return emptyList()
        val q = normalize(query); val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val direct = find(q)
        return all.asSequence().filter { category == null || it.category == category }
            .filter { e -> q.isEmpty() || e == direct || e.id == q || words.all { it in terms.getValue(e.id) } }
            .sortedBy { e -> if (e == direct || e.id == q || normalize(e.english) == q || normalize(e.russian) == q) 0 else 1 }
            .take(limit).toList()
    }

    /** Keep the existing wire-level six reactions in the same order. No protocol change. */
    public val reactions: List<String> = listOf("👍", "❤️", "😂", "😮", "😢", "🔥")
    public val packs: List<StickerPack> = listOf(
        pack("fluent-emotions", "3D Emotions", "3D Эмоции", setOf(EmojiCategory.FACES, EmojiCategory.GESTURES, EmojiCategory.SYMBOLS)),
        pack("fluent-animals", "Little Animals", "Зверята", setOf(EmojiCategory.ANIMALS)),
        pack("fluent-food", "Food & Mood", "Еда и настроение", setOf(EmojiCategory.FOOD)),
    )
    private fun pack(id: String, en: String, ru: String, categories: Set<EmojiCategory>): StickerPack {
        val stickers = all.filter { it.category in categories }.map { Sticker(it.id, it) }
        return StickerPack(id, en, ru, stickers.first().id, stickers, credit)
    }
    public fun pack(id: String): StickerPack? = packs.firstOrNull { it.id == id }
    public fun sticker(pack: String, id: String): Sticker? = this.pack(pack)?.stickers?.firstOrNull { it.id == id }
}
