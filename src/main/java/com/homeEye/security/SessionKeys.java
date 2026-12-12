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
}
