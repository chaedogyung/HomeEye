document.addEventListener("DOMContentLoaded", function () {
    const btnCamera = document.getElementById("btnCamera");
    const btnViewer = document.getElementById("btnViewer");
    const loginLink = document.getElementById("loginLink");
    const logoutLink = document.getElementById("logoutLink");

    const ROLE_ROUTE = {
        CAMERA:  { url: '/camera', label: '카메라 송출 화면' },
        MONITOR: { url: '/viewer', label: 'CCTV 뷰어 화면' }
    };

    let isAuthenticated = false;
    let myDevice = null;
    let isRegistering = false;

    // 송출/뷰어 화면에서 메인으로 돌아온 경우 자동 이동을 1회 건너뜁니다.
    const skipAutoEnter = sessionStorage.getItem("skipAutoEnter") === "1";
    sessionStorage.removeItem("skipAutoEnter");

    // 기존 localStorage에 남아있던 deviceId가 있다면 1회 서버 암호화 HttpOnly 쿠키로 이전 후 삭제
    const legacyDeviceId = localStorage.getItem("deviceId");

    fetch('/bff/session/init', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ legacyDeviceId: legacyDeviceId })
    }).then(res => {
        if (!res.ok) throw new Error("Session init failed");
        return res.json();
    }).then(data => {
        // 암호화 HttpOnly 쿠키 발급 완료 → 브라우저 localStorage의 민감 값 제거
        localStorage.removeItem("jwtToken");
        localStorage.removeItem("deviceId");

        isAuthenticated = Boolean(data && data.authenticated);
        if (!isAuthenticated) {
            if (logoutLink) logoutLink.style.display = 'none';
            if (loginLink) loginLink.style.display = 'inline-block';
            return;
        }

        if (loginLink) loginLink.style.display = 'none';
        if (logoutLink) logoutLink.style.display = 'inline-block';

        myDevice = data.currentDevice || null;
        if (myDevice && ROLE_ROUTE[myDevice.deviceRole]) {
            updateActionButtons(myDevice);
            if (!skipAutoEnter) {
                showAutoEnterBanner(myDevice);
            }
        }

        renderDeviceList(data.devices || []);
    }).catch(() => {
        if (logoutLink) logoutLink.style.display = 'none';
        if (loginLink) loginLink.style.display = 'inline-block';
    });

    function updateActionButtons(device) {
        const setButtonText = (btn, title, desc) => {
            if (!btn) return;
            const titleEl = btn.querySelector(".btn-title");
            const descEl = btn.querySelector(".btn-desc");
            if (titleEl) titleEl.textContent = title;
            if (descEl) descEl.textContent = desc;
        };

        if (device.deviceRole === 'CAMERA') {
            setButtonText(
                btnCamera,
                '카메라 송출 시작',
                `등록된 카메라(${device.deviceName})로 바로 영상을 송출합니다`
            );
            setButtonText(
                btnViewer,
                '뷰어로 역할 변경',
                '이 기기를 뷰어로 변경하여 CCTV 화면을 확인합니다'
            );
        } else if (device.deviceRole === 'MONITOR') {
            setButtonText(
                btnCamera,
                '카메라로 역할 변경',
                '이 기기를 카메라로 변경하여 CCTV로 사용합니다'
            );
            setButtonText(
                btnViewer,
                'CCTV 화면 보기',
                `등록된 뷰어(${device.deviceName})로 바로 CCTV 화면을 확인합니다`
            );
        }
    }

    function showAutoEnterBanner(device) {
        const route = ROLE_ROUTE[device.deviceRole];
        const banner = document.getElementById("autoEnterBanner");
        const countdownEl = document.getElementById("autoEnterCountdown");
        const btnNow = document.getElementById("btnAutoEnterNow");
        const btnCancel = document.getElementById("btnAutoEnterCancel");
        if (!banner) {
            window.location.href = route.url;
            return;
        }

        document.getElementById("autoEnterTitle").textContent =
            `'${device.deviceName}' 은(는) 이미 등록된 기기입니다`;
        document.getElementById("autoEnterTarget").textContent = route.label;
        banner.style.display = 'block';

        let remaining = 3;
        countdownEl.textContent = remaining;
        const timer = setInterval(() => {
            remaining--;
            countdownEl.textContent = remaining;
            if (remaining <= 0) {
                clearInterval(timer);
                window.location.href = route.url;
            }
        }, 1000);

        btnNow.onclick = () => {
            clearInterval(timer);
            window.location.href = route.url;
        };
        btnCancel.onclick = () => {
            clearInterval(timer);
            banner.style.display = 'none';
        };
    }

    function renderDeviceList(devices) {
        const listSection = document.getElementById("deviceListSection");
        const listContainer = document.getElementById("deviceListContainer");
        if (!devices || devices.length === 0) return;

        listSection.style.display = 'block';
        listContainer.innerHTML = '';

        devices.forEach(device => {
            const isCurrent = Boolean(device.current);
            const iconClass = device.deviceRole === 'CAMERA' ? 'fa-video' : 'fa-mobile-screen-button';
            const roleText = device.deviceRole === 'CAMERA' ? '카메라' : '뷰어';

            const item = document.createElement('div');
            item.style = 'padding: 15px; background: rgba(0,0,0,0.2); border-radius: 8px; color: white; display: flex; justify-content: space-between; align-items: center; gap: 10px;';

            const infoWrap = document.createElement('div');
            infoWrap.style = 'min-width: 0; word-break: break-word;';

            const titleRow = document.createElement('div');
            titleRow.style = 'font-weight: bold; margin-bottom: 5px;';
            titleRow.innerHTML = `<i class="fa-solid ${iconClass}"></i> `;
            titleRow.appendChild(document.createTextNode(`${device.deviceName}${isCurrent ? ' (현재 기기)' : ''}`));

            const roleRow = document.createElement('div');
            roleRow.style = 'font-size: 0.85rem; color: #ccc;';
            roleRow.textContent = `역할: ${roleText}`;

            infoWrap.appendChild(titleRow);
            infoWrap.appendChild(roleRow);
            item.appendChild(infoWrap);

            const btnGroup = document.createElement('div');
            btnGroup.style = 'display: flex; align-items: center; gap: 6px; flex-shrink: 0;';

            if (isCurrent && ROLE_ROUTE[device.deviceRole]) {
                const enterBtn = document.createElement('button');
                enterBtn.textContent = device.deviceRole === 'CAMERA' ? '송출 시작' : '뷰어 열기';
                enterBtn.style = 'padding: 8px 12px; border: none; border-radius: 5px; background: #22c55e; color: white; cursor: pointer; font-weight: bold;';
                enterBtn.onclick = () => {
                    window.location.href = ROLE_ROUTE[device.deviceRole].url;
                };
                btnGroup.appendChild(enterBtn);
            } else if (device.deviceRole === 'CAMERA') {
                const connectBtn = document.createElement('button');
                connectBtn.textContent = 'CCTV 접속';
                connectBtn.style = 'padding: 8px 12px; border: none; border-radius: 5px; background: #3b82f6; color: white; cursor: pointer; font-weight: bold;';
                connectBtn.onclick = () => openCameraInViewer(device.deviceToken);
                btnGroup.appendChild(connectBtn);
            }

            const deleteBtn = document.createElement('button');
            deleteBtn.innerHTML = '<i class="fa-solid fa-trash"></i>';
            deleteBtn.title = '기기 삭제';
            deleteBtn.style = 'padding: 8px 10px; border: 1px solid rgba(239,68,68,0.5); border-radius: 5px; background: rgba(239,68,68,0.15); color: #f87171; cursor: pointer;';
            deleteBtn.onclick = () => deleteDevice(device);
            btnGroup.appendChild(deleteBtn);

            item.appendChild(btnGroup);
            listContainer.appendChild(item);
        });
    }

    // URL에 cameraId를 노출하지 않고 서버 세션에 암호화 토큰 전달 후 /viewer 로 이동
    async function openCameraInViewer(deviceToken) {
        try {
            await fetch('/bff/viewer/focus', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ deviceToken: deviceToken })
            });
        } catch (_) {
        }
        window.location.href = '/viewer';
    }

    if (btnCamera) {
        btnCamera.addEventListener("click", function(e) {
            e.preventDefault();
            if (!isAuthenticated) {
                alert("로그인이 필요한 서비스입니다. 먼저 로그인을 진행해 주세요.");
                window.location.href = '/login';
                return;
            }
            if (myDevice && myDevice.deviceRole === 'CAMERA') {
                window.location.href = '/camera';
                return;
            }
            window.location.href = '/add-camera';
        });
    }

    if (btnViewer) {
        btnViewer.addEventListener("click", function(e) {
            e.preventDefault();
            if (!isAuthenticated) {
                alert("로그인이 필요한 서비스입니다. 먼저 로그인을 진행해 주세요.");
                window.location.href = '/login';
                return;
            }
            if (myDevice && myDevice.deviceRole === 'MONITOR') {
                window.location.href = '/viewer';
                return;
            }
            registerDevice("MONITOR", "/viewer");
        });
    }

    async function submitDeviceRegistration(deviceName, role, redirectUrl, forceReplace) {
        const res = await fetch('/bff/devices/register', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({
                deviceName: deviceName,
                deviceRole: role,
                forceReplace: forceReplace
            })
        });

        if (res.status === 401) {
            alert("세션이 만료되었습니다. 다시 로그인해 주세요.");
            window.location.href = '/login';
            return;
        }

        if (res.ok) {
            window.location.href = redirectUrl;
            return;
        }

        const msg = await res.text();
        if (res.status === 409 && !forceReplace) {
            const shouldReplace = confirm(
                msg + "\n\n기존 뷰어 등록을 해제하고 현재 기기를 뷰어로 등록하시겠습니까?"
            );
            if (shouldReplace) {
                await submitDeviceRegistration(deviceName, role, redirectUrl, true);
            }
            return;
        }

        alert(msg || "기기 등록에 실패했습니다.");
    }

    function registerDevice(role, redirectUrl) {
        if (isRegistering) return;
        const input = prompt("이 기기의 이름을 입력하세요 (예: 내 핸드폰, 거실 CCTV)", "새 기기");
        if (!input || !input.trim()) return;

        isRegistering = true;
        submitDeviceRegistration(input.trim(), role, redirectUrl, false)
            .catch(() => alert("서버 연결 실패"))
            .finally(() => {
                isRegistering = false;
            });
    }

    function deleteDevice(device) {
        if (!confirm(`'${device.deviceName}' 기기를 목록에서 삭제하시겠습니까?`)) return;

        fetch('/bff/devices/delete', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ deviceToken: device.deviceToken })
        }).then(async res => {
            if (res.status === 401) {
                alert("세션이 만료되었습니다. 다시 로그인해 주세요.");
                window.location.href = '/login';
                return;
            }
            if (res.ok) {
                window.location.reload();
            } else {
                const msg = await res.text();
                alert(msg || "기기 삭제에 실패했습니다.");
            }
        }).catch(() => alert("서버 연결 실패"));
    }

    if (logoutLink) {
        logoutLink.addEventListener("click", function (e) {
            e.preventDefault();
            fetch('/bff/auth/logout', { method: 'POST' })
                .finally(() => {
                    localStorage.removeItem("jwtToken");
                    localStorage.removeItem("deviceId");
                    alert("로그아웃 되었습니다.");
                    window.location.reload();
                });
        });
    }
});

