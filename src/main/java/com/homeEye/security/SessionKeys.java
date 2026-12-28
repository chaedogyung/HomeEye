package com.homeEye.security;

/**
 * 브라우저에 민감 정보(JWT, 리프레시 토큰, 이메일, 포커스 대상 원본 기기 ID)를 노출하지 않고
 * 서버 측 {@code HttpSession} 에만 보관하기 위한 세션 속성 키 상수 모음입니다.
 */
public final class SessionKeys {

    private SessionKeys() {
    }

    /** HomeEyeData 인증용 액세스 JWT 토큰 */
    public static final String JWT_TOKEN = "HE_JWT_TOKEN";
    /** 액세스 토큰 자동 갱신 및 원격 로그아웃 무효화 연동용 리프레시 토큰 */
    public static final String REFRESH_TOKEN = "HE_REFRESH_TOKEN";
    /** 동일 계정 시그널링 방(roomId) 매칭용 소문자 정규화 사용자 이메일 */
    public static final String USER_EMAIL = "HE_USER_EMAIL";
    /** 뷰어 진입 시 확대 포커스할 카메라의 원본 기기 ID (URL 쿼리스트링 노출 방지) */
    public static final String FOCUS_CAMERA_ID = "HE_FOCUS_CAMERA_ID";
    /** 로그인 제공자 구분 ("GOOGLE" 또는 "LOCAL") */
    public static final String LOGIN_PROVIDER = "HE_LOGIN_PROVIDER";
    /** Google Drive 자동 녹화 업로드용 Google OAuth 액세스 토큰 (서버 세션 전용) */
    public static final String GOOGLE_ACCESS_TOKEN = "HE_GOOGLE_ACCESS_TOKEN";
    /** 장시간 CCTV 녹화 시 Google 액세스 토큰 자동 갱신용 리프레시 토큰 (서버 세션 전용) */
    public static final String GOOGLE_REFRESH_TOKEN = "HE_GOOGLE_REFRESH_TOKEN";
    /** Google 액세스 토큰 만료 시각 (Unix epoch seconds) */
    public static final String GOOGLE_TOKEN_EXPIRES_AT = "HE_GOOGLE_TOKEN_EXPIRES_AT";
    /** Google Drive(drive.file) 권한 승인 여부 */
    public static final String GOOGLE_DRIVE_ENABLED = "HE_GOOGLE_DRIVE_ENABLED";
    /** 카메라 등록 시 사용자가 선택한 Google Drive 자동 업로드 활성화 여부 */
    public static final String GOOGLE_DRIVE_OPT_IN = "HE_GOOGLE_DRIVE_OPT_IN";
    /** 세션 하이재킹 방어용 User-Agent SHA-256 핑거프린트 */
    public static final String UA_FINGERPRINT = "HE_SESSION_UA_HASH";
    /** 세션 절대 수명(14일) 검증용 최초 인증 시각(epoch ms) */
    public static final String CREATED_EPOCH_MS = "HE_SESSION_CREATED_MS";
}
