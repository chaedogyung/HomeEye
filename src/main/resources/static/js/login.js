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

    // 3. API 서버(포트 8081)로 회원가입(AJAX) 요청 전송
    $('#signupForm').on('submit', function (e) {
        e.preventDefault();

        // 1. 기존에 떠있던 유효성 검사 에러 메시지(빨간 글씨) 초기화
        $('.validation-error').remove();

        const signupData = {
            nickname: $(this).find('input[type="text"]').val(),
            email: $(this).find('input[type="email"]').val(),
            password: $(this).find('input[type="password"]').val()
        };

        // 현재 접속한 기기의 IP(또는 도메인)를 자동으로 감지하여 데이터 서버(8081)로 요청
        const apiHost = 'http://' + window.location.hostname + ':8081';

        $.ajax({
            url: apiHost + '/users/new',
            type: 'POST',
            contentType: 'application/json',
            data: JSON.stringify(signupData),
            success: function (response) {
                showMessage("회원가입이 성공적으로 완료되었습니다!", 'success');
                // 폼 입력창 비우기 및 로그인 화면으로 부드럽게 전환
                $('#signupForm')[0].reset();
                $('#showLogin').click(); // 로그인 폼으로 전환 함수 호출 대신 클릭 이벤트 트리거
            },
            error: function (xhr) {
                // HTTP 400 Bad Request (유효성 검사 실패 또는 중복 가입 에러)
                if (xhr.status === 400) {
                    try {
                        // 서버에서 보낸 에러 데이터(JSON Map) 파싱 시도
                        const errors = JSON.parse(xhr.responseText);

                        // JSON 파싱에 성공했다면 (@Valid 유효성 검사 에러인 경우)
                        // 각 입력 필드 바로 밑에 빨간색 경고 메시지를 추가합니다.
                        for (let field in errors) {
                            let inputSelector = '';
                            if (field === 'nickname') inputSelector = 'input[type="text"]';
                            else if (field === 'email') inputSelector = 'input[type="email"]';
                            else if (field === 'password') inputSelector = 'input[type="password"]';

                            const inputField = $('#signupForm').find(inputSelector);
                            if (inputField.length > 0) {
                                // 입력창 바로 밑에 작은 빨간 글씨로 에러 메시지 삽입
                                inputField.after(`<div class="validation-error" style="color: #ff6b6b; font-size: 0.85rem; margin-top: 5px; margin-bottom: 15px; text-align: left; padding-left: 15px;">${errors[field]}</div>`);
                            }
                        }
                    } catch (e) {
                        // JSON 파싱에 실패했다면 (단순 문자열로 넘어온 '중복 가입' 에러인 경우)
                        // 화면 상단 공통 메시지 박스로 띄워줍니다.
                        showMessage(xhr.responseText, 'error');
                    }
                } else {
                    showMessage("서버 오류가 발생했습니다. 잠시 후 시도해주세요.", 'error');
                }
            }
        });
    });

    // 4. 로그인 요청 처리 (임시)
    $('#loginForm').on('submit', function (e) {
        e.preventDefault();

        const loginData = {
            email: $(this).find('input[type="email"]').val(),
            password: $(this).find('input[type="password"]').val()
        };

        // 현재 접속한 기기의 IP(또는 도메인)를 자동으로 감지하여 데이터 서버(8081)로 요청
        const apiHost = 'http://' + window.location.hostname + ':8081';

        $.ajax({
            url: apiHost + '/users/login',
            type: 'POST',
            contentType: 'application/json',
            data: JSON.stringify(loginData),
            success: function (response) {
                // 핵심 로직: 서버로부터 받은 JWT 토큰을 브라우저 로컬 스토리지에 안전하게 보관!
                localStorage.setItem("jwtToken", response.token);

                showMessage("로그인 성공! 메인 화면으로 이동합니다.", 'success');
                setTimeout(function () {
                    window.location.href = '/';
                }, 1500);
            },
            error: function (xhr) {
                if (xhr.status === 401) {
                    showMessage("이메일 또는 비밀번호를 다시 확인해주세요.", 'error');
                } else {
                    showMessage("서버 오류가 발생했습니다. 잠시 후 시도해주세요.", 'error');
                }
            }
        });
    });
});
