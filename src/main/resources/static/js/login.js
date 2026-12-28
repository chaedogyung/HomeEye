/**
 * HomeEye 로그인 / 회원가입 화면 스크립트 (login.js)
 *
 * 주요 역할:
 * 1. 로그인 폼과 회원가입 폼 간 화면 전환 및 안내 메시지 표시
 * 2. BFF 엔드포인트(/bff/auth/signup, /bff/auth/login)를 통한 인증 처리
 *    (JWT 및 Refresh Token은 서버 HttpSession에만 저장되어 브라우저에 노출되지 않음)
 * 3. 서버 유효성 검증 에러 메시지 출력 시 .text()를 사용해 DOM XSS 공격 차단
 */
$(document).ready(function () {

    // 1. 메시지 출력 헬퍼 함수 (alert 대체)
    function showMessage(message, isError) {
        var $box = $('#messageBox');
        $box.text(message)
            .removeClass('msg-success msg-error')
            .addClass(isError ? 'msg-error' : 'msg-success')
            .slideDown(300);

        // 3초 후 자동으로 메시지 숨김
        setTimeout(function () {
            $box.slideUp(300);
        }, 3000);
    }

    // 1-1. Google OAuth 리다이렉트 에러 메시지 처리
    const urlParams = new URLSearchParams(window.location.search);
    const oauthError = urlParams.get('oauthError');
    if (oauthError) {
        const oauthErrorMessages = {
            not_configured: 'Google 로그인 설정(Client ID/Secret)이 아직 등록되지 않았습니다.',
            cancelled: 'Google 로그인이 취소되었습니다.',
            invalid_state: '보안 검증(state)에 실패했습니다. 다시 시도해주세요.',
            account_conflict: '이미 다른 소셜 계정에 연동되었거나 자동 연동이 제한된 이메일입니다.',
            failed: 'Google 로그인 처리 중 오류가 발생했습니다. 잠시 후 다시 시도해주세요.'
        };
        showMessage(oauthErrorMessages[oauthError] || oauthErrorMessages.failed, true);
        if (window.history && window.history.replaceState) {
            window.history.replaceState({}, document.title, window.location.pathname);
        }
    }

    $('#googleLoginBtn').on('click', function () {
        localStorage.removeItem("jwtToken");
        localStorage.removeItem("deviceId");
    });

    // 2. 화면 전환 토글 로직 (jQuery 애니메이션 적용)
    $('#showSignup').on('click', function () {
        $('#loginFormWrapper').hide();
        $('#signupFormWrapper').fadeIn(400);
        $('#pageTitle').text('회원가입');
        $('#messageBox').hide(); // 전환 시 메시지 초기화
    });

    $('#showLogin').on('click', function () {
        $('#signupFormWrapper').hide();
        $('#loginFormWrapper').fadeIn(400);
        $('#pageTitle').text('HomeEye');
        $('#messageBox').hide();
    });

    // 3. 회원가입 요청 전송 (BFF 경유)
    $('#signupForm').on('submit', function (e) {
        e.preventDefault();

        // 1. 기존에 떠있던 유효성 검사 에러 메시지(빨간 글씨) 초기화
        $('.validation-error').remove();

        const signupData = {
            nickname: $(this).find('input[type="text"]').val(),
            email: $(this).find('input[type="email"]').val(),
            password: $(this).find('input[type="password"]').val()
        };

        $.ajax({
            url: '/bff/auth/signup',
            type: 'POST',
            contentType: 'application/json',
            data: JSON.stringify(signupData),
            success: function () {
                showMessage("회원가입이 성공적으로 완료되었습니다!", 'success');
                $('#signupForm')[0].reset();
                $('#showLogin').click();
            },
            error: function (xhr) {
                if (xhr.status === 400) {
                    try {
                        const errors = JSON.parse(xhr.responseText);
                        for (let field in errors) {
                            let inputSelector = '';
                            if (field === 'nickname') inputSelector = 'input[type="text"]';
                            else if (field === 'email') inputSelector = 'input[type="email"]';
                            else if (field === 'password') inputSelector = 'input[type="password"]';

                            const inputField = $('#signupForm').find(inputSelector);
                            if (inputField.length > 0) {
                                const $err = $('<div class="validation-error"></div>')
                                    .css({
                                        color: '#ff6b6b',
                                        'font-size': '0.85rem',
                                        'margin-top': '5px',
                                        'margin-bottom': '15px',
                                        'text-align': 'left',
                                        'padding-left': '15px'
                                    })
                                    .text(String(errors[field] ?? ''));
                                inputField.after($err);
                            }
                        }
                    } catch (e) {
                        showMessage(xhr.responseText, 'error');
                    }
                } else {
                    showMessage("서버 오류가 발생했습니다. 잠시 후 시도해주세요.", 'error');
                }
            }
        });
    });

    // 비밀번호 강도 실시간 안내 (백엔드 PasswordSecurityValidator 정책과 동일)
    $('#signupPassword').on('input', function () {
        const pw = $(this).val() || '';
        const $meter = $('#pwStrengthMeter');
        if (!pw) { $meter.text(''); return; }
        let cats = 0;
        if (/[a-z]/.test(pw)) cats++;
        if (/[A-Z]/.test(pw)) cats++;
        if (/[0-9]/.test(pw)) cats++;
        if (/[^A-Za-z0-9]/.test(pw)) cats++;

        if (pw.length < 8 || cats < 3) {
            $meter.css('color', '#f87171').text('보안 강도: 약함 — 8자 이상 + 대/소문자·숫자·특수문자 중 3종 이상 조합 필요');
        } else if (pw.length >= 12 && cats === 4) {
            $meter.css('color', '#4ade80').text('보안 강도: 매우 안전');
        } else {
            $meter.css('color', '#60a5fa').text('보안 강도: 안전 (가입 가능)');
        }
    });

    // 4. 로그인 요청 처리 (JWT는 서버 세션에만 저장, 브라우저는 HttpOnly 세션 쿠키만 보유)
    $('#loginForm').on('submit', function (e) {
        e.preventDefault();

        const legacyDeviceId = localStorage.getItem("deviceId");
        const loginData = {
            email: $(this).find('input[type="email"]').val(),
            password: $(this).find('input[type="password"]').val(),
            legacyDeviceId: legacyDeviceId
        };

        $.ajax({
            url: '/bff/auth/login',
            type: 'POST',
            contentType: 'application/json',
            data: JSON.stringify(loginData),
            success: function () {
                // 기존 localStorage에 남아있던 민감 값(JWT, 평문 deviceId) 즉시 제거
                localStorage.removeItem("jwtToken");
                localStorage.removeItem("deviceId");

                showMessage("로그인 성공! 메인 화면으로 이동합니다.", 'success');
                setTimeout(function () {
                    window.location.href = '/';
                }, 1000);
            },
            error: function (xhr) {
                if (xhr.status === 429) {
                    try {
                        const res = JSON.parse(xhr.responseText);
                        showMessage(res.message || "로그인 시도가 너무 많습니다. 잠시 후 다시 시도해 주세요.", 'error');
                    } catch (e) {
                        showMessage("로그인 시도가 너무 많습니다. 잠시 후 다시 시도해 주세요.", 'error');
                    }
                } else if (xhr.status === 401) {
                    showMessage("이메일 또는 비밀번호를 다시 확인해주세요.", 'error');
                } else {
                    showMessage("서버 오류가 발생했습니다. 잠시 후 시도해주세요.", 'error');
                }
            }
        });
    });
});

