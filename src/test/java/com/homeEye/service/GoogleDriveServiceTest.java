package com.homeEye.service;

import com.homeEye.security.SessionKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpSession;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GoogleDriveServiceTest {

    @Mock
    private GoogleOAuthService googleOAuthService;

    private GoogleDriveService driveService;

    @BeforeEach
    void setUp() {
        driveService = new GoogleDriveService(googleOAuthService);
    }

    @Test
    void isDriveReadyRequiresGoogleProviderDriveScopeAndToken() {
        MockHttpSession session = new MockHttpSession();
        assertFalse(driveService.isDriveReady(session));

        session.setAttribute(SessionKeys.LOGIN_PROVIDER, "LOCAL");
        session.setAttribute(SessionKeys.GOOGLE_DRIVE_ENABLED, true);
        session.setAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN, "token-1");
        assertFalse(driveService.isDriveReady(session));

        session.setAttribute(SessionKeys.LOGIN_PROVIDER, "GOOGLE");
        assertTrue(driveService.isDriveReady(session));

        session.setAttribute(SessionKeys.GOOGLE_DRIVE_ENABLED, false);
        assertFalse(driveService.isDriveReady(session));
    }

    @Test
    void sanitizeDriveNameAndEscapeQueryPreventPathAndQueryInjection() {
        assertEquals("거실_카메라_1", GoogleDriveService.sanitizeDriveName("거실/카메라:1", "카메라"));
        assertEquals("카메라", GoogleDriveService.sanitizeDriveName("   ", "카메라"));
        assertEquals("O\\'Brien\\\\Cam", GoogleDriveService.escapeDriveQueryLiteral("O'Brien\\Cam"));
    }

    @Test
    void normalizeVideoMimeTypeAndBuildFileName() {
        assertEquals("video/webm", GoogleDriveService.normalizeVideoMimeType("video/webm;codecs=vp9,opus"));
        assertEquals("video/mp4", GoogleDriveService.normalizeVideoMimeType("video/mp4"));
        assertEquals("video/webm", GoogleDriveService.normalizeVideoMimeType("application/octet-stream"));

        String webmName = GoogleDriveService.buildRecordingFileName("현관 카메라", "video/webm");
        assertTrue(webmName.startsWith("현관 카메라_"));
        assertTrue(webmName.endsWith(".webm"));

        String mp4Name = GoogleDriveService.buildRecordingFileName("거실", "video/mp4");
        assertTrue(mp4Name.endsWith(".mp4"));
    }

    @Test
    void resolveValidAccessTokenRefreshesWhenNearExpiry() {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN, "expired-token");
        session.setAttribute(SessionKeys.GOOGLE_REFRESH_TOKEN, "refresh-token-1");
        session.setAttribute(SessionKeys.GOOGLE_TOKEN_EXPIRES_AT, Instant.now().getEpochSecond() + 10);

        long nextExp = Instant.now().getEpochSecond() + 3600;
        when(googleOAuthService.refreshAccessToken("refresh-token-1"))
                .thenReturn(new GoogleOAuthService.RefreshedToken("fresh-token-2", nextExp));

        String resolved = driveService.resolveValidAccessToken(session, false);
        assertEquals("fresh-token-2", resolved);
        assertEquals("fresh-token-2", session.getAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN));
        assertEquals(nextExp, session.getAttribute(SessionKeys.GOOGLE_TOKEN_EXPIRES_AT));
    }

    @Test
    void buildMultipartRelatedBodyFormatsMetadataAndMediaBytes() throws Exception {
        byte[] media = "fake-webm-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] body = driveService.buildMultipartRelatedBody("BOUNDARY123", "{\"name\":\"cam.webm\"}", "video/webm", media);
        String text = new String(body, StandardCharsets.UTF_8);

        assertTrue(text.contains("--BOUNDARY123\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{\"name\":\"cam.webm\"}"));
        assertTrue(text.contains("--BOUNDARY123\r\nContent-Type: video/webm\r\n\r\nfake-webm-bytes"));
        assertTrue(text.endsWith("--BOUNDARY123--\r\n"));
    }
}
