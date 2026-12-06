package com.mcal.markdown

import kotlin.test.*

class MarkdownTest {
    @Test fun nestedFormattingUsesUtf16Offsets() {
        val combined=Markdown.inline("***совмещено***")
        assertEquals("совмещено",combined.text)
        assertEquals(setOf(Markdown.Kind.BOLD,Markdown.Kind.ITALIC),combined.entities.map{it.kind}.toSet())
        val value = Markdown.inline("😀 **жирный _курсив_** и `a_b()`")
        assertEquals("😀 жирный курсив и a_b()", value.text)
        val bold = value.entities.single { it.kind == Markdown.Kind.BOLD }
        assertEquals("жирный курсив",value.text.substring(bold.start,bold.end))
        assertEquals(3,bold.start)
        assertEquals("курсив",value.entities.single { it.kind==Markdown.Kind.ITALIC }.let { value.text.substring(it.start,it.end) })
        assertEquals("a_b()",value.entities.single { it.kind==Markdown.Kind.CODE }.let { value.text.substring(it.start,it.end) })
    }
    @Test fun codeIsLiteralAndLanguageIsRetained() {
        val document = Markdown.parse("Пример\n```kt\nval text = \"**test**\"\n```\nПосле")
        assertEquals(3,document.blocks.size)
        assertEquals(Markdown.Block.Code("val text = \"**test**\"","kt"),document.blocks[1])
        assertEquals(Markdown.Block.Code("val x = 1","kt"),Markdown.parse("```kt val x = 1```").blocks.single())
        assertEquals(Markdown.Block.Code("hello world"),Markdown.parse("```hello world```").blocks.single())
        assertEquals(Markdown.Block.Code("hello"),Markdown.parse("```hello```").blocks.single())
    }
    @Test fun kotlinStringsAndNestedCommentsAreNotHighlightedAsExecutableKeywords(){
        val source="val text = \"fun class\" /* outer /* val */ end */ // return\n42"
        val tokens=KotlinSyntax.tokens(source)
        assertEquals(listOf("val"),tokens.filter{it.kind==KotlinSyntax.Kind.KEYWORD}.map{source.substring(it.start,it.end)})
        assertEquals(2,tokens.count{it.kind==KotlinSyntax.Kind.COMMENT})
        assertEquals("42",tokens.last().let{source.substring(it.start,it.end)})
    }
    @Test fun incompleteAndEscapedMarkupStaysReadable() {
        assertEquals("**incomplete `code",Markdown.inline("**incomplete `code").text)
        assertEquals("**literal** file_name.txt",Markdown.inline("\\*\\*literal\\*\\* file_name.txt").text)
        assertEquals("before ```kt broken",Markdown.parse("before ```kt broken").plainText)
    }
    @Test fun unsafeLinksRemainLiteralAndCannotBeOpened() {
        listOf("javascript:alert(1)","data:text/html,test","file:///etc/passwd","https://name@evil.test","https://a.test\n").forEach { assertNull(Markdown.safeUrl(it)) }
        assertEquals("[click](javascript:alert)",Markdown.inline("[click](javascript:alert)").text)
        val value=Markdown.inline("[**сайт**](https://example.test/a) https://example.test.")
        assertEquals("сайт https://example.test.",value.text)
        assertEquals(2,value.entities.count { it.kind==Markdown.Kind.LINK })
    }
    @Test fun quoteAndBoundedAdversarialInput() {
        val document=Markdown.parse("> **цитата**\n> дальше\nтекст")
        assertEquals("цитата\nдальше",(document.blocks[0] as Markdown.Block.Quote).content.text)
        val huge="**".repeat(9000)
        assertEquals(huge,Markdown.parse(huge).plainText)
        val text="* [] ".repeat(3000)
        assertTrue(Markdown.inline(text).entities.size<=512)
    }
}
