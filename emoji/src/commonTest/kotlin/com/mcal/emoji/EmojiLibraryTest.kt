package com.mcal.emoji

import kotlin.coroutines.*
import kotlin.test.*

class EmojiLibraryTest {
    @Test fun categoriesAndPacksAreCompleteWithoutDuplicatingAssets() {
        assertEquals(100, EmojiCatalog.all.size)
        assertEquals(100, EmojiCatalog.all.map { it.id }.distinct().size)
        assertEquals(100, EmojiCatalog.all.map { it.asset.path }.distinct().size)
        assertEquals(setOf("fluent-emotions", "fluent-animals", "fluent-food"), EmojiCatalog.packs.map { it.id }.toSet())
        assertEquals(EmojiCatalog.all.map { it.id }.toSet(), EmojiCatalog.packs.flatMap { it.stickers }.map { it.id }.toSet())
        assertTrue(EmojiCatalog.packs.all { it.credit.license == "MIT" && it.stickers.any { sticker -> sticker.id == it.cover } })
        assertTrue(EmojiCatalog.reactions.all { EmojiCatalog.find(it) != null })
    }
    @Test fun searchWorksInBothLanguagesAndPreservesModifiersAndPresentation() {
        assertEquals("🐱", EmojiCatalog.search("кот").first().unicode)
        assertEquals("🐱", EmojiCatalog.search("cat face").first().unicode)
        assertEquals("🦔", EmojiCatalog.search("ёжик").first().unicode)
        assertEquals("🦔", EmojiCatalog.search("ежик").first().unicode)
        assertEquals(EmojiCatalog.find("❤️"), EmojiCatalog.find("❤"))
        assertNull(EmojiCatalog.find("❤\uFE0E"))
        assertNull(EmojiCatalog.find("👍🏽"))
        assertEquals(1, EmojiCatalog.search("", limit=1).size)
        assertTrue(EmojiCatalog.search("", limit=0).isEmpty())
        assertTrue(EmojiCatalog.search("кот", EmojiCategory.FOOD).isEmpty())
    }
    @Test fun backspaceDoesNotSplitEmojiFamiliesFlagsKeycapsOrSkinTone() {
        for (emoji in listOf("👨‍👩‍👧‍👦", "🇷🇺", "1️⃣", "👍🏽", "❤️", "🏴\uDB40\uDC67\uDB40\uDC62\uDB40\uDC65\uDB40\uDC6E\uDB40\uDC67\uDB40\uDC7F")) {
            val text="a${emoji}b"; val result=EmojiUnicode.eraseBefore(text, text.length-1)
            assertEquals(EmojiEdit("ab",1), result, emoji)
        }
        assertEquals(EmojiEdit("",0),EmojiUnicode.eraseBefore("",0))
        assertFailsWith<IllegalArgumentException>{EmojiUnicode.codepointId("\uD83D")}
    }
    @Test fun insertionAndInlineRunsUseOriginalUtf16Offsets() {
        val edit=EmojiUnicode.insert("a😀b",2,2,"❤️")
        assertEquals(EmojiEdit("a❤️b",3),edit)
        val value="Привет ❤️ 👨‍👩‍👧‍👦 👍🏽!"
        val runs=EmojiCatalog.runs(value)
        assertEquals(1,runs.count { it is EmojiRun.Glyph })
        assertEquals(value,runs.joinToString(""){value.substring(it.start,it.end)})
        assertEquals(EmojiUnicode.codepointId("❤️"),"2764-fe0f")
    }
    @Test fun recentFavoritesAndInstalledPacksRoundTripWithoutCrossAccountState() {
        val cat=assertNotNull(EmojiCatalog.find("🐱")); val fox=assertNotNull(EmojiCatalog.find("🦊"))
        val key=StickerKey("fluent-animals",cat.id)
        val original=EmojiShelf().use(cat).use(fox).use(cat).favorite(cat).use(key).favorite(key).install("fluent-food",false)
        val restored=EmojiShelf.restore(original.entries())
        assertEquals(original,restored);assertEquals(listOf(cat.id,fox.id),restored.recent)
        assertTrue(EmojiShelf().recent.isEmpty());assertTrue(EmojiShelf().favorites.isEmpty())
        assertEquals(emptyList(),restored.favorite(cat).favorites)
        assertTrue(EmojiShelf.restore(mapOf("recent" to "unknown,${cat.id},${cat.id}")).recent==listOf(cat.id))
        assertFailsWith<IllegalArgumentException>{restored.install("unknown",true)}
        assertFailsWith<IllegalArgumentException>{restored.install(key.pack,false).use(key)}
    }
    @Test fun imageHeaderIsValidatedBeforePlatformDecoding() {
        val asset=EmojiAsset("emoji/fluent-3d/1f600.png",256,256,24,"0".repeat(64))
        val header=byteArrayOf(-119,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82,0,0,1,0,0,0,1,0)
        fun load(bytes:ByteArray):Result<ByteArray> {
            var result:Result<ByteArray>?=null
            suspend { EmojiAssets { path->assertEquals(asset.path,path);bytes }.load(asset) }.startCoroutine(object:Continuation<ByteArray>{
                override val context=EmptyCoroutineContext
                override fun resumeWith(value:Result<ByteArray>){result=value}
            })
            return checkNotNull(result)
        }
        assertContentEquals(header,load(header).getOrThrow())
        assertTrue(load(header.copyOf(23)).isFailure)
        assertTrue(load(header.copyOf().also{it[0]=0}).isFailure)
        assertTrue(load(header.copyOf().also{it[19]=1}).isFailure)
        assertFailsWith<IllegalArgumentException>{EmojiAsset("../escape.png",1,1,24,"0".repeat(64))}
    }
}
