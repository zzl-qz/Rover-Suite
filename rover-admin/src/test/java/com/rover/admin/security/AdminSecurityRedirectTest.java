package com.rover.admin.security;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * IKVCMU：登录回跳只挡 {@code //}，{@code /\evil.com} 可跳到任意外站。
 *
 * <p>浏览器按 WHATWG URL 规范把反斜杠当斜杠处理，因此只判断前缀不够。
 */
class AdminSecurityRedirectTest {

    // ---------- 正常路径：站内路径必须原样返回 ----------

    @Test
    @DisplayName("普通站内路径原样放行")
    void internalPathsArePreserved() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/"));
        assertEquals("/routes", AdminSecurityConfiguration.safeRedirect("/routes"));
        assertEquals("/agent/workspace?id=1", AdminSecurityConfiguration.safeRedirect("/agent/workspace?id=1"));
        assertEquals("/a/b/c#frag", AdminSecurityConfiguration.safeRedirect("/a/b/c#frag"));
        assertEquals("/%E8%B7%AF%E5%BE%84", AdminSecurityConfiguration.safeRedirect("/%E8%B7%AF%E5%BE%84"));
    }

    // ---------- 攻击路径：必须回退到 / ----------

    @Test
    @DisplayName("协议相对地址 //evil.com 被拒绝")
    void protocolRelativeIsRejected() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("//evil.com"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("//evil.com/path"));
    }

    @Test
    @DisplayName("反斜杠绕过 /\\evil.com 被拒绝（本期 bug）")
    void backslashBypassIsRejected() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/\\evil.com"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/\\evil.com/path"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/\\/evil.com"));
    }

    @Test
    @DisplayName("路径中间出现反斜杠也被拒绝")
    void embeddedBackslashIsRejected() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a\\b"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a/b\\evil.com"));
    }

    @Test
    @DisplayName("绝对地址因为没有以 / 开头而被拒绝")
    void absoluteUrlsAreRejected() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("https://evil.com"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("javascript:alert(1)"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("evil.com"));
    }

    @Test
    @DisplayName("控制字符被拒绝")
    void controlCharactersAreRejected() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a\nb"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a\rb"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a\tb"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a\u0000b"));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/a\u007fb"));
    }

    @Test
    @DisplayName("空值与空白回退到根路径")
    void blankFallsBackToRoot() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect(null));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect(""));
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("   "));
    }

    // ---------- 边界 ----------

    @Test
    @DisplayName("只有单个斜杠时保持为根路径")
    void singleSlashStaysRoot() {
        assertEquals("/", AdminSecurityConfiguration.safeRedirect("/"));
    }

    @Test
    @DisplayName("第二个字符不是斜杠或反斜杠的多段路径正常放行")
    void secondCharNormalIsAllowed() {
        assertEquals("/a/../b", AdminSecurityConfiguration.safeRedirect("/a/../b"));
        assertEquals("/-evil", AdminSecurityConfiguration.safeRedirect("/-evil"));
        assertEquals("/.evil", AdminSecurityConfiguration.safeRedirect("/.evil"));
    }
}