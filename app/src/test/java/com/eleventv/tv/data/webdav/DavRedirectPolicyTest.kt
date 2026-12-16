package com.eleventv.tv.data.webdav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebDAV 重定向策略：只跟同主机、不降级、同协议不换端口。
 *
 * 跟随重定向时每次都会重新附带 `Authorization: Basic ...`，所以「不把凭据发给
 * 目标地址」是安全边界，不是体验问题——这里把允许与拒绝的边界逐条钉死。
 */
class DavRedirectPolicyTest {

    private fun follow(current: String, location: String): String {
        val r = DavRedirectPolicy.resolve(current, location)
        assertTrue("应允许跟随：$current -> $location，实际 $r", r is DavRedirectPolicy.Result.Follow)
        return (r as DavRedirectPolicy.Result.Follow).url
    }

    private fun unsafe(current: String, location: String) {
        val r = DavRedirectPolicy.resolve(current, location)
        assertTrue("应拒绝：$current -> $location，实际 $r", r is DavRedirectPolicy.Result.Unsafe)
    }

    @Test
    fun `同主机同协议同端口的相对与绝对跳转允许`() {
        assertEquals(
            "http://nas.local:5005/media/",
            follow("http://nas.local:5005/media", "/media/"),
        )
        assertEquals(
            "http://nas.local:5005/other/x",
            follow("http://nas.local:5005/media/a", "http://nas.local:5005/other/x"),
        )
    }

    @Test
    fun `主机名大小写不同视为同一主机`() {
        assertEquals(
            "http://nas.local:5005/b",
            follow("http://NAS.LOCAL:5005/a", "http://nas.local:5005/b"),
        )
    }

    @Test
    fun `HTTP 升级到 HTTPS 允许且可换端口`() {
        // NAS 常把 5005(HTTP) 301 到 5006(HTTPS)，这是升级不是降级
        assertEquals(
            "https://nas.local:5006/media/",
            follow("http://nas.local:5005/media", "https://nas.local:5006/media/"),
        )
    }

    @Test
    fun `默认端口写法省略或不省略视为同一端口`() {
        assertEquals(
            "https://nas.local:443/media/",
            follow("https://nas.local:443/media", "/media/"),
        )
    }

    @Test
    fun `跨主机重定向一律拒绝`() {
        unsafe("http://nas.local:5005/a", "http://evil.example:5005/a")
        unsafe("https://nas.local:5006/a", "https://192.168.1.99:5006/a")
        // protocol-relative 也可能跨主机
        unsafe("http://nas.local:5005/a", "//evil.example/a")
    }

    @Test
    fun `HTTPS 降级到 HTTP 拒绝`() {
        unsafe("https://nas.local:5006/a", "http://nas.local:5006/a")
        unsafe("https://nas.local/a", "http://nas.local/a")
    }

    @Test
    fun `同协议换端口视为换服务并拒绝`() {
        // 同主机的另一个明文端口可能是完全不同的服务，Basic 凭据不能带过去
        unsafe("http://nas.local:5005/a", "http://nas.local:5006/a")
        unsafe("https://nas.local:5006/a", "https://nas.local:8443/a")
    }

    @Test
    fun `带 userinfo 的目标拒绝`() {
        // 不把凭据拼进 URL，也不跟到 `http://user:pass@nas/`
        unsafe("https://nas.local:5006/a", "https://user:pass@nas.local:5006/b")
        unsafe("https://nas.local:5006/a", "http://user@nas.local:5005/b")
    }

    @Test
    fun `非 http 协议或非法 Location 忽略而非报错`() {
        assertEquals(
            DavRedirectPolicy.Result.Ignore,
            DavRedirectPolicy.resolve("https://nas.local:5006/a", "javascript:alert(1)"),
        )
        assertEquals(
            DavRedirectPolicy.Result.Ignore,
            DavRedirectPolicy.resolve("https://nas.local:5006/a", "   "),
        )
        assertEquals(
            DavRedirectPolicy.Result.Ignore,
            DavRedirectPolicy.resolve("https://nas.local:5006/a", "http://[::1"),
        )
    }

    @Test
    fun `含下划线的主机名也能正确比较同主机`() {
        // Java URI 对下划线主机 getHost() 可能为 null，需用 authority 兜底
        assertEquals(
            "http://my_nas:5005/b",
            follow("http://my_nas:5005/a", "http://my_nas:5005/b"),
        )
        unsafe("http://my_nas:5005/a", "http://other_nas:5005/b")
    }

    @Test
    fun `IPv6 同主机跳转允许`() {
        assertEquals(
            "http://[::1]:5005/b",
            follow("http://[::1]:5005/a", "/b"),
        )
        unsafe("http://[::1]:5005/a", "http://[::2]:5005/b")
    }
}
