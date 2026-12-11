@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, WebViewHostApi::class)
package com.mcal.webview

import cnames.structs.nk_webview
import kotlinx.cinterop.*

/** No CInterop function references. The header forward declaration lives in cnames.structs. */
internal class NativeWebViewAbi(helper: WebViewNativeHelper) {
    val create = helper.symbol("nk_webview_create").reinterpret<CFunction<(Int, ULong, ULong, Int, Int, CPointer<ByteVar>?, CPointer<CFunction<(CPointer<ByteVar>?, Int, Int, COpaquePointer?) -> Int>>?, CPointer<CFunction<(Int, ULong, CPointer<ByteVar>?, CPointer<ByteVar>?, Double, Int, Int, COpaquePointer?) -> Unit>>?, COpaquePointer?) -> CPointer<nk_webview>?>>()
    val last_error = helper.symbol("nk_webview_last_error").reinterpret<CFunction<() -> CPointer<ByteVar>?>>()
    val capabilities = helper.symbol("nk_webview_capabilities").reinterpret<CFunction<(CPointer<nk_webview>?) -> Int>>()
    val load_url = helper.symbol("nk_webview_load_url").reinterpret<CFunction<(CPointer<nk_webview>?, CPointer<ByteVar>?) -> Unit>>()
    val load_html = helper.symbol("nk_webview_load_html").reinterpret<CFunction<(CPointer<nk_webview>?, CPointer<ByteVar>?, CPointer<ByteVar>?) -> Unit>>()
    val stop = helper.symbol("nk_webview_stop").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val reload = helper.symbol("nk_webview_reload").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val clear_focus = helper.symbol("nk_webview_clear_focus").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val focus = helper.symbol("nk_webview_focus").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val pump = helper.symbol("nk_webview_pump").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val close = helper.symbol("nk_webview_close").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val destroy = helper.symbol("nk_webview_destroy").reinterpret<CFunction<(CPointer<nk_webview>?) -> Unit>>()
    val back = helper.symbol("nk_webview_back").reinterpret<CFunction<(CPointer<nk_webview>?) -> Int>>()
    val forward = helper.symbol("nk_webview_forward").reinterpret<CFunction<(CPointer<nk_webview>?) -> Int>>()
    val finished = helper.symbol("nk_webview_finished").reinterpret<CFunction<(CPointer<nk_webview>?) -> Int>>()
    val bounds = helper.symbol("nk_webview_bounds").reinterpret<CFunction<(CPointer<nk_webview>?, Double, Double, Double, Double) -> Unit>>()
    val clip = helper.symbol("nk_webview_clip").reinterpret<CFunction<(CPointer<nk_webview>?, Double, Double, Double, Double, Int) -> Unit>>()
    val visible = helper.symbol("nk_webview_visible").reinterpret<CFunction<(CPointer<nk_webview>?, Int) -> Unit>>()
    val evaluate = helper.symbol("nk_webview_evaluate").reinterpret<CFunction<(CPointer<nk_webview>?, ULong, CPointer<ByteVar>?) -> Unit>>()
    val cancel_script = helper.symbol("nk_webview_cancel_script").reinterpret<CFunction<(CPointer<nk_webview>?, ULong) -> Unit>>()
}
