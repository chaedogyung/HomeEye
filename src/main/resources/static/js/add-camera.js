document.addEventListener("DOMContentLoaded", function () {
    const legacyDeviceId = localStorage.getItem("deviceId");
    let isGoogleLogin = false;
    let isDriveReady = false;

    // 구글 로그인 및 Google Drive 연동 상태 확인 (버튼 조기 클릭 시 누락 방지를 위해 Promise 보관)
    const driveStatusPromise = fetch('/bff/drive/status', { method: 'POST' })
        .then(res => res.ok ? res.json() : null)
        .then(status => {
            if (status) {
                isGoogleLogin = Boolean(status.googleLogin);
                isDriveReady = Boolean(status.driveReady);
            }
        })
        .catch(() => {});

    // 뷰어 목록 불러오기 (서버 세션 인증 기반)
    fetch('/bff/devices/list', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ legacyDeviceId: legacyDeviceId })
    }).then(res => {
        if (res.status === 401) {
            alert("로그인이 필요합니다.");
            window.location.href = '/login';
            return null;
        }
        if (res.ok) {
            localStorage.removeItem("jwtToken");
            localStorage.removeItem("deviceId");
            return res.json();
        }
        throw new Error("Failed to load devices");
    }).then(devices => {
        if (!devices) return;
        const listContainer = document.getElementById("viewerListContainer");
        const emptyMessage = document.getElementById("emptyViewerMessage");

        const viewers = devices.filter(d => d.deviceRole === 'MONITOR');

        if (viewers.length > 0) {
            viewers.forEach(viewer => {
                const item = document.createElement('div');
                item.className = 'viewer-item';

                item.innerHTML = `
                    <div class="viewer-thumbnail">
                        <i class="fa-solid fa-video viewer-thumbnail-icon"></i>
                        <span class="viewer-thumbnail-badge">CCTV 화면 썸네일</span>
                    </div>
                    <div class="viewer-info">
                        <i class="fa-solid fa-mobile-screen-button viewer-icon"></i>
                        <span class="viewer-name"></span>
                    </div>
                `;
                item.querySelector('.viewer-name').textContent = viewer.deviceName;
                listContainer.appendChild(item);
            });
        } else {
            emptyMessage.style.display = 'block';
        }
    }).catch(() => {
        const emptyMessage = document.getElementById("emptyViewerMessage");
        emptyMessage.innerText = '뷰어 목록을 불러오지 못했습니다.';
        emptyMessage.style.display = 'block';
    });

    // 기기 추가 처리 (deviceId는 서버 HttpOnly 쿠키에서 자동 주입)
    const btnAddDevice = document.getElementById("btnAddDevice");
    btnAddDevice.addEventListener("click", async function(e) {
        e.preventDefault();
        const deviceNameInput = document.getElementById("deviceName");
        let deviceName = deviceNameInput.value.trim();

        if (!deviceName) {
            deviceName = "새 카메라 기기";
        }

        await driveStatusPromise;

        // Google 로그인 사용자는 카메라 등록 시 Google Drive 자동 업로드 여부를 선택 알럿 창으로 확인
        let driveUploadEnabled = false;
        if (isGoogleLogin) {
            driveUploadEnabled = confirm(
                `'${deviceName}' 카메라의 CCTV 영상을 Google Drive(HomeEye/${deviceName} 폴더)에 자동으로 녹화·업로드하시겠습니까?\n\n` +
                `[확인] Google Drive 자동 업로드 사용\n` +
                `[취소] 실시간 송출만 사용 (업로드 안 함)`
            );
        }

        fetch('/bff/devices/register', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                deviceName: deviceName,
                deviceRole: "CAMERA",
                driveUploadEnabled: driveUploadEnabled
            })
        }).then(async res => {
            if (res.status === 401) {
                alert("로그인이 필요합니다.");
                window.location.href = '/login';
                return;
            }
            if (res.ok) {
                if (isGoogleLogin && driveUploadEnabled && !isDriveReady) {
                    const connectNow = confirm(
                        "카메라 등록이 완료되었습니다.\n" +
                        "Google Drive 자동 업로드를 위해 드라이브 저장 권한 허용이 필요합니다.\n" +
                        "지금 Google 계정 권한을 연결하시겠습니까?"
                    );
                    if (connectNow) {
                        window.location.href = '/oauth2/authorization/google';
                        return;
                    }
                }
                window.location.href = '/camera';
            } else {
                const errorText = await res.text();
                alert("기기 등록에 실패했습니다. 사유: " + errorText);
            }
        }).catch(() => {
            alert("서버 연결 실패");
        });
    });
});

