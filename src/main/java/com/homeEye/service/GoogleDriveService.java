package com.homeEye.service;

import com.homeEye.security.SessionKeys;
import jakarta.servlet.http.HttpSession;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Google 로그인 사용자의 Google Drive에 CCTV 카메라별 폴더({@code HomeEye/<카메라명>})를 자동 생성하고
 * 녹화된 영상 클립을 업로드하는 서비스입니다.
 * - 최소 권한 스코프({@code drive.file})만 사용하여 앱이 생성한 폴더/파일만 관리합니다.
 * - 액세스 토큰 만료 시 서버 세션의 Google refresh_token으로 자동 갱신 후 재시도합니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GoogleDriveService {

    public static final String ROOT_FOLDER_NAME = "HomeEye";
    private static final String FOLDER_MIME_TYPE = "application/vnd.google-apps.folder";
    private static final String DRIVE_FILES_URL = "https://www.googleapis.com/drive/v3/files";
    private static final String DRIVE_UPLOAD_URL = "https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id,name,webViewLink";
    private static final long TOKEN_REFRESH_MARGIN_SECONDS = 90L;
    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter FILE_TIMESTAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private final GoogleOAuthService googleOAuthService;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final ConcurrentHashMap<String, String> folderIdCache = new ConcurrentHashMap<>();

    public record UploadResult(String fileId, String fileName, String folderPath, String webViewLink) {
    }

    public static class DriveAuthRequiredException extends RuntimeException {
        public DriveAuthRequiredException(String message) {
            super(message);
        }
    }

    private static class DriveHttpException extends RuntimeException {
        private final int statusCode;

        DriveHttpException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        int getStatusCode() {
            return statusCode;
        }
    }

    /**
     * 현재 세션이 Google Drive 자동 녹화 업로드를 수행할 수 있는 상태인지 확인합니다.
     */
    public boolean isDriveReady(HttpSession session) {
        if (session == null) {
            return false;
        }
        Object provider = session.getAttribute(SessionKeys.LOGIN_PROVIDER);
        if (!"GOOGLE".equals(provider)) {
            return false;
        }
        Object enabled = session.getAttribute(SessionKeys.GOOGLE_DRIVE_ENABLED);
        if (!Boolean.TRUE.equals(enabled)) {
            return false;
        }
        String accessToken = getSessionString(session, SessionKeys.GOOGLE_ACCESS_TOKEN);
        String refreshToken = getSessionString(session, SessionKeys.GOOGLE_REFRESH_TOKEN);
        return (accessToken != null && !accessToken.isBlank())
                || (refreshToken != null && !refreshToken.isBlank());
    }

    /**
     * 녹화된 카메라 영상 바이트를 사용자의 Google Drive {@code HomeEye/<카메라명>} 폴더에 업로드합니다.
     */
    public UploadResult uploadCameraRecording(HttpSession session,
                                              String userEmail,
                                              String cameraName,
                                              String mimeType,
                                              byte[] videoBytes) {
        if (!isDriveReady(session)) {
            throw new DriveAuthRequiredException("Google Drive 연동 권한이 필요합니다. Google 계정으로 다시 로그인해 주세요.");
        }
        if (videoBytes == null || videoBytes.length == 0) {
            throw new IllegalArgumentException("업로드할 영상 데이터가 비어 있습니다.");
        }

        String safeCameraName = sanitizeDriveName(cameraName, "카메라");
        String safeMimeType = normalizeVideoMimeType(mimeType);
        String fileName = buildRecordingFileName(safeCameraName, safeMimeType);
        String ownerKey = (userEmail != null && !userEmail.isBlank())
                ? userEmail.trim().toLowerCase(Locale.ROOT)
                : session.getId();

        String accessToken = resolveValidAccessToken(session, false);
        try {
            return executeUploadWithFolderRetry(accessToken, ownerKey, safeCameraName, fileName, safeMimeType, videoBytes);
        } catch (DriveHttpException e) {
            if (e.getStatusCode() == 401) {
                // 액세스 토큰 만료/취소 시 refresh_token으로 1회 자동 갱신 후 재시도
                String refreshedToken = resolveValidAccessToken(session, true);
                return executeUploadWithFolderRetry(refreshedToken, ownerKey, safeCameraName, fileName, safeMimeType, videoBytes);
            }
            if (e.getStatusCode() == 403) {
                throw new DriveAuthRequiredException("Google Drive 쓰기 권한이 부족합니다. Google 계정으로 다시 로그인해 권한을 허용해 주세요.");
            }
            throw new IllegalStateException("Google Drive 업로드 실패 (HTTP " + e.getStatusCode() + ")", e);
        }
    }

    private UploadResult executeUploadWithFolderRetry(String accessToken,
                                                      String ownerKey,
                                                      String safeCameraName,
                                                      String fileName,
                                                      String safeMimeType,
                                                      byte[] videoBytes) {
        try {
            return doUpload(accessToken, ownerKey, safeCameraName, fileName, safeMimeType, videoBytes);
        } catch (DriveHttpException e) {
            if (e.getStatusCode() == 404) {
                // 사용자가 Drive에서 폴더를 수동 삭제한 경우 캐시를 비우고 재생성 후 1회 재시도
                evictFolderCache(ownerKey, safeCameraName);
                return doUpload(accessToken, ownerKey, safeCameraName, fileName, safeMimeType, videoBytes);
            }
            throw e;
        }
    }

    private UploadResult doUpload(String accessToken,
                                  String ownerKey,
                                  String safeCameraName,
                                  String fileName,
                                  String safeMimeType,
                                  byte[] videoBytes) {
        String rootCacheKey = ownerKey + "::ROOT";
        String rootFolderId = ensureFolder(accessToken, rootCacheKey, ROOT_FOLDER_NAME, null);

        String cameraCacheKey = ownerKey + "::CAM::" + safeCameraName;
        String cameraFolderId = ensureFolder(accessToken, cameraCacheKey, safeCameraName, rootFolderId);

        UploadResult raw = uploadMultipartFile(accessToken, cameraFolderId, fileName, safeMimeType, videoBytes);
        return new UploadResult(
                raw.fileId(),
                raw.fileName(),
                ROOT_FOLDER_NAME + "/" + safeCameraName,
                raw.webViewLink()
        );
    }

    private void evictFolderCache(String ownerKey, String safeCameraName) {
        folderIdCache.remove(ownerKey + "::ROOT");
        folderIdCache.remove(ownerKey + "::CAM::" + safeCameraName);
    }

    String resolveValidAccessToken(HttpSession session, boolean forceRefresh) {
        String accessToken = getSessionString(session, SessionKeys.GOOGLE_ACCESS_TOKEN);
        String refreshToken = getSessionString(session, SessionKeys.GOOGLE_REFRESH_TOKEN);
        long expiresAt = getSessionLong(session, SessionKeys.GOOGLE_TOKEN_EXPIRES_AT);
        long now = Instant.now().getEpochSecond();

        boolean needsRefresh = forceRefresh
                || accessToken == null
                || accessToken.isBlank()
                || (expiresAt > 0 && now >= expiresAt - TOKEN_REFRESH_MARGIN_SECONDS);

        if (!needsRefresh) {
            return accessToken;
        }

        if (refreshToken == null || refreshToken.isBlank()) {
            if (!forceRefresh && accessToken != null && !accessToken.isBlank()) {
                return accessToken;
            }
            throw new DriveAuthRequiredException("Google 인증 토큰이 만료되었습니다. Google 계정으로 다시 로그인해 주세요.");
        }

        try {
            GoogleOAuthService.RefreshedToken refreshed = googleOAuthService.refreshAccessToken(refreshToken);
            session.setAttribute(SessionKeys.GOOGLE_ACCESS_TOKEN, refreshed.accessToken());
            session.setAttribute(SessionKeys.GOOGLE_TOKEN_EXPIRES_AT, refreshed.expiresAtEpochSeconds());
            return refreshed.accessToken();
        } catch (Exception e) {
            log.warn("Google Drive access token refresh failed: {}", e.getMessage());
            throw new DriveAuthRequiredException("Google Drive 토큰 갱신에 실패했습니다. Google 계정으로 다시 로그인해 주세요.");
        }
    }

    private String ensureFolder(String accessToken, String cacheKey, String folderName, String parentFolderId) {
        String cached = folderIdCache.get(cacheKey);
        if (cached != null && !cached.isBlank()) {
            return cached;
        }

        String foundId = findFolderId(accessToken, folderName, parentFolderId);
        if (foundId != null && !foundId.isBlank()) {
            folderIdCache.put(cacheKey, foundId);
            return foundId;
        }

        String createdId = createFolder(accessToken, folderName, parentFolderId);
        folderIdCache.put(cacheKey, createdId);
        return createdId;
    }

    private String findFolderId(String accessToken, String folderName, String parentFolderId) {
        String parentClause = (parentFolderId == null || parentFolderId.isBlank())
                ? "'root' in parents"
                : "'" + escapeDriveQueryLiteral(parentFolderId) + "' in parents";

        String query = "mimeType='" + FOLDER_MIME_TYPE + "'"
                + " and name='" + escapeDriveQueryLiteral(folderName) + "'"
                + " and " + parentClause
                + " and trashed=false";

        String url = DRIVE_FILES_URL
                + "?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
                + "&fields=files(id,name)&pageSize=1&spaces=drive";

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();

        HttpResponse<String> response = sendStringRequest(request);
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new DriveHttpException(response.statusCode(), "Drive folder search failed");
        }

        try {
            JsonNode root = objectMapper.readTree(response.body());
            JsonNode files = root.get("files");
            if (files != null && files.isArray() && !files.isEmpty()) {
                JsonNode first = files.get(0);
                if (first.hasNonNull("id")) {
                    return first.get("id").asString("");
                }
            }
            return null;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse Drive folder search response", e);
        }
    }

    private String createFolder(String accessToken, String folderName, String parentFolderId) {
        try {
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("name", folderName);
            metadata.put("mimeType", FOLDER_MIME_TYPE);
            if (parentFolderId != null && !parentFolderId.isBlank()) {
                metadata.put("parents", List.of(parentFolderId));
            }
            String jsonBody = objectMapper.writeValueAsString(metadata);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(DRIVE_FILES_URL + "?fields=id,name"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = sendStringRequest(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new DriveHttpException(response.statusCode(), "Drive folder creation failed");
            }

            JsonNode root = objectMapper.readTree(response.body());
            String folderId = root.hasNonNull("id") ? root.get("id").asString("") : "";
            if (folderId.isBlank()) {
                throw new IllegalStateException("Drive folder creation response missing id");
            }
            return folderId;
        } catch (DriveHttpException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to create Google Drive folder", e);
        }
    }

    private UploadResult uploadMultipartFile(String accessToken,
                                             String parentFolderId,
                                             String fileName,
                                             String mimeType,
                                             byte[] videoBytes) {
        try {
            String boundary = "HomeEyeDriveBoundary" + UUID.randomUUID().toString().replace("-", "");

            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("name", fileName);
            metadata.put("parents", List.of(parentFolderId));
            String metadataJson = objectMapper.writeValueAsString(metadata);

            byte[] multipartBody = buildMultipartRelatedBody(boundary, metadataJson, mimeType, videoBytes);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(DRIVE_UPLOAD_URL))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + accessToken)
                    .header("Content-Type", "multipart/related; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody))
                    .build();

            HttpResponse<String> response = sendStringRequest(request);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new DriveHttpException(response.statusCode(), "Drive file upload failed");
            }

            JsonNode root = objectMapper.readTree(response.body());
            String fileId = root.hasNonNull("id") ? root.get("id").asString("") : "";
            String savedName = root.hasNonNull("name") ? root.get("name").asString(fileName) : fileName;
            String webViewLink = root.hasNonNull("webViewLink") ? root.get("webViewLink").asString("") : "";
            return new UploadResult(fileId, savedName, "", webViewLink);
        } catch (DriveHttpException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to upload video to Google Drive", e);
        }
    }

    byte[] buildMultipartRelatedBody(String boundary, String metadataJson, String mimeType, byte[] mediaBytes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(metadataJson.length() + mediaBytes.length + 256);
        String part1 = "--" + boundary + "\r\n"
                + "Content-Type: application/json; charset=UTF-8\r\n\r\n"
                + metadataJson + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Type: " + mimeType + "\r\n\r\n";
        out.write(part1.getBytes(StandardCharsets.UTF_8));
        out.write(mediaBytes);
        String closing = "\r\n--" + boundary + "--\r\n";
        out.write(closing.getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private HttpResponse<String> sendStringRequest(HttpRequest request) {
        try {
            HttpClient client = googleOAuthService.getHttpClient();
            return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("Google Drive API communication error", e);
        }
    }

    public static String sanitizeDriveName(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String cleaned = raw
                .replaceAll("[\\r\\n\\t\\p{Cntrl}]", " ")
                .replaceAll("[\\\\/:*?\"<>|]", "_")
                .replace("..", "_")
                .trim()
                .replaceAll("\\s+", " ");
        if (cleaned.isBlank()) {
            return fallback;
        }
        return cleaned.length() > 60 ? cleaned.substring(0, 60).trim() : cleaned;
    }

    public static String escapeDriveQueryLiteral(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("'", "\\'");
    }

    public static String normalizeVideoMimeType(String rawMimeType) {
        if (rawMimeType == null || rawMimeType.isBlank()) {
            return "video/webm";
        }
        String base = rawMimeType.split(";")[0].trim().toLowerCase(Locale.ROOT);
        return switch (base) {
            case "video/mp4", "video/x-matroska", "video/webm" -> base;
            default -> "video/webm";
        };
    }

    public static String buildRecordingFileName(String safeCameraName, String normalizedMimeType) {
        String ext = switch (normalizedMimeType) {
            case "video/mp4" -> "mp4";
            case "video/x-matroska" -> "mkv";
            default -> "webm";
        };
        String timestamp = ZonedDateTime.now(SEOUL_ZONE).format(FILE_TIMESTAMP_FORMAT);
        return safeCameraName + "_" + timestamp + "." + ext;
    }

    private String getSessionString(HttpSession session, String key) {
        if (session == null) {
            return null;
        }
        Object val = session.getAttribute(key);
        return val instanceof String s ? s : null;
    }

    private long getSessionLong(HttpSession session, String key) {
        if (session == null) {
            return 0L;
        }
        Object val = session.getAttribute(key);
        return val instanceof Long l ? l : 0L;
    }
}
