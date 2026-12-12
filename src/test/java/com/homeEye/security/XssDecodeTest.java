package com.homeEye.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * HomeEye 웹/BFF/시그널링 계층의 {@link XssDecode} XSS 방어 유틸리티 단위 테스트입니다.
 */
class XssDecodeTest {

    /** 직접 삽입된 script/img/svg 태그, 인라인 이벤트 핸들러, javascript: 스킴 제거 검증 */
    @Test
    void stripsDirectScriptAndEventHandlers() {
        assertEquals("", XssDecode.cleanXss("<script>alert('xss')</script>"));
        assertEquals("거실 카메라", XssDecode.cleanXss("<script>alert(1)</script>거실 카메라"));
        assertEquals("", XssDecode.cleanXss("<img src=x onerror=alert(1)>"));
        assertEquals("", XssDecode.cleanXss("<svg onload=alert(1)></svg>"));
        assertEquals("alert(1)", XssDecode.cleanXss("javascript:alert(1)"));
    }

    /** HTML 엔티티(&lt;, &#60;, &#x3C;), 이중 인코딩(&amp;lt;), URL 인코딩(%3C) 우회 공격 차단 검증 */
    @Test
    void defeatsHtmlEntityDoubleEncodingAndUrlBypass() {
        assertEquals("", XssDecode.cleanXss("&lt;script&gt;alert(1)&lt;/script&gt;"));
        assertEquals("", XssDecode.cleanXss("&#60;script&#62;alert(1)&#60;/script&#62;"));
        assertEquals("", XssDecode.cleanXss("&#x3C;img src=x onerror=alert(1)&#x3E;"));
        assertEquals("", XssDecode.cleanXss("&amp;lt;script&amp;gt;alert(1)&amp;lt;/script&amp;gt;"));
        assertEquals("", XssDecode.cleanXss("%3Cscript%3Ealert(1)%3C/script%3E"));
        assertTrue(XssDecode.containsXss("&#x3C;script&#x3E;alert(1)&#x3C;/script&#x3E;"));
    }

    /** 정상 한글·괄호 보존 및 HTML 출력용 인코딩/안전 디코딩 검증 */
    @Test
    void preservesNormalKoreanAndSafeText() {
        assertEquals("거실 카메라 (1층)", XssDecode.cleanXss("거실 카메라 (1층)"));
        assertEquals("거실 & 안방 (1층)", XssDecode.decodeSafe("거실 &amp; 안방 (1층)"));
        assertEquals("&lt;b&gt;test&lt;&#47;b&gt;", XssDecode.encode("<b>test</b>"));
        assertFalse(XssDecode.containsXss("거실 카메라 (1층)"));
    }

    /** 서버 중계 프레임(relay_frame)의 Data URL에서 SVG XSS를 차단하고 래스터 이미지만 허용하는지 검증 */
    @Test
    void validatesRelayFrameImageDataUrl() {
        assertTrue(XssDecode.isSafeRelayImageDataUrl("data:image/jpeg;base64,/9j/4AAQSkZJRg=="));
        assertTrue(XssDecode.isSafeRelayImageDataUrl("data:image/webp;base64,UklGRh4AAABXRUJQ"));
        assertFalse(XssDecode.isSafeRelayImageDataUrl("data:image/svg+xml;base64,PHN2ZyBvbmxvYWQ9YWxlcnQoMSk+PC9zdmc+"));
        assertFalse(XssDecode.isSafeRelayImageDataUrl("javascript:alert(1)"));
    }
}
