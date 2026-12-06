package com.mcal.markdown

/** Small bounded lexer, never evaluates user code. Unknown languages remain plain code. */
public object KotlinSyntax {
    public enum class Kind { KEYWORD, STRING, COMMENT, NUMBER, ANNOTATION }
    public data class Token(val kind:Kind,val start:Int,val end:Int)
    private val keywords=setOf("abstract","actual","annotation","as","break","by","catch","class","companion","const","constructor","continue","crossinline","data","delegate","do","dynamic","else","enum","expect","external","false","field","file","final","finally","for","fun","get","if","import","in","infix","init","inline","inner","interface","internal","is","it","lateinit","noinline","null","object","open","operator","out","override","package","param","private","property","protected","public","receiver","reified","return","sealed","set","setparam","super","suspend","tailrec","this","throw","true","try","typealias","typeof","val","value","var","vararg","when","where","while")
    public fun tokens(text:String):List<Token>{
        if(text.length>Markdown.MAX_SOURCE)return emptyList()
        val result=ArrayList<Token>();var i=0
        while(i<text.length && result.size<512){val start=i;val c=text[i];var kind:Kind?=null
            when {
                text.startsWith("//",i)->{kind=Kind.COMMENT;i=text.indexOf('\n',i).takeIf{it>=0} ?: text.length}
                text.startsWith("/*",i)->{kind=Kind.COMMENT;i+=2;var depth=1;while(i<text.length && depth>0){if(text.startsWith("/*",i)){depth++;i+=2}else if(text.startsWith("*/",i)){depth--;i+=2}else i++}}
                text.startsWith("\"\"\"",i)->{kind=Kind.STRING;i=text.indexOf("\"\"\"",i+3).takeIf{it>=0}?.plus(3) ?: text.length}
                c=='\"' || c=='\''->{kind=Kind.STRING;i++;while(i<text.length){if(text[i]=='\\'){i=minOf(i+2,text.length);continue};if(text[i++]==c)break}}
                c=='@'->{kind=Kind.ANNOTATION;i++;while(i<text.length && (text[i].isLetterOrDigit()||text[i] in "_."))i++}
                c.isDigit()->{kind=Kind.NUMBER;i++;while(i<text.length && (text[i].isLetterOrDigit()||text[i] in "_."))i++}
                c.isLetter() || c=='_'->{i++;while(i<text.length && (text[i].isLetterOrDigit()||text[i]=='_'))i++;if(text.substring(start,i) in keywords)kind=Kind.KEYWORD}
                else->i++
            }
            if(kind!=null)result+=Token(kind,start,i)
        }
        return result
    }
}
