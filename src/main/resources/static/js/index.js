document.addEventListener("DOMContentLoaded", function () {
    // 브라우저 저장소에서 토큰(출입증)을 꺼내옵니다.
    const token = localStorage.getItem("jwtToken");

    const btnCamera = document.getElementById("btnCamera");
    const btnViewer = document.getElementById("btnViewer");
    const loginLink = document.getElementById("loginLink");
    const logoutLink = document.getElementById("logoutLink");

    // UUID 생성 함수
    function generateUUID() {
        return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function(c) {
            var r = Math.random() * 16 | 0, v = c == 'x' ? r : (r & 0x3 | 0x8);
            return v.toString(16);
        });
    }

    let deviceId = localStorage.getItem("deviceId");
    if (!deviceId) {
        deviceId = generateUUID();
        localStorage.setItem("deviceId", deviceId);
    }

    if (token) {
        if (loginLink) loginLink.style.display = 'none';
        if (logoutLink) logoutLink.style.display = 'inline-block';

        const apiHost = 'http://' + window.location.hostname + ':8081';

        // 현재 기기의 등록 정보 (등록 확인 API 결과)
        let myDevice = null;

        // 역할별 이동 경로
        const ROLE_ROUTE = {
            CAMERA:  { url: '/camera', label: '카메라 송출 화면' },
            MONITOR: { url: '/viewer', label: 'CCTV 뷰어 화면' }
        };

        // 송출/뷰어 화면에서 메인으로 돌아온 경우 자동 이동을 1회 건너뜁니다. (무한 리다이렉트 방지)
        const skipAutoEnter = sessionStorage.getItem("skipAutoEnter") === "1";
        sessionStorage.removeItem("skipAutoEnter");

        // ===== 1. 현재 기기가 이 계정에 이미 등록되어 있는지 확인 =====
        fetch(apiHost + '/api/devices/check', {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + token
            },
            body: JSON.stringify({ deviceId: deviceId })
        }).then(res => {
            if (res.ok) return res.json();
            if (res.status === 404) return null; // 미등록 기기
            throw new Error("Failed to check device (" + res.status + ")");
        }).then(device => {
            myDevice = device;
            if (!device || !ROLE_ROUTE[device.deviceRole]) return;

            updateActionButtons(device);

            if (!skipAutoEnter) {
                showAutoEnterBanner(device);
            }
        }).catch(err => console.error(err));

        // 이미 등록된 기기일 경우 "현재 기기를 ~로 등록" 문구를 역할에 맞는 이름으로 교체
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

        // 등록된 기기 → 카운트다운 후 송출(또는 뷰어) 화면으로 자동 이동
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

            document.getElementById("autoEnterTitle").innerText =
                `'${device.deviceName}' 은(는) 이미 등록된 기기입니다`;
            document.getElementById("autoEnterTarget").innerText = route.label;
            banner.style.display = 'block';

            let remaining = 3;
            countdownEl.innerText = remaining;
            const timer = setInterval(() => {
                remaining--;
                countdownEl.innerText = remaining;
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

        // 기기 목록 불러오기
        fetch(apiHost + '/api/devices/list', {
            method: 'POST',
            headers: {
                'Authorization': 'Bearer ' + token
            }
        }).then(res => {
            if(res.ok) return res.json();
            throw new Error("Failed to load devices");
        }).then(devices => {
            const listSection = document.getElementById("deviceListSection");
            const listContainer = document.getElementById("deviceListContainer");
            
            if (devices && devices.length > 0) {
                listSection.style.display = 'block';
                listContainer.innerHTML = '';
                devices.forEach(device => {
                    const isCurrent = device.deviceId === deviceId;
                    const icon = device.deviceRole === 'CAMERA' ? '<i class="fa-solid fa-video"></i>' : '<i class="fa-solid fa-mobile-screen-button"></i>';
                    const roleText = device.deviceRole === 'CAMERA' ? '카메라' : '뷰어';
                    
                    const item = document.createElement('div');
                    item.style = 'padding: 15px; background: rgba(0,0,0,0.2); border-radius: 8px; color: white; display: flex; justify-content: space-between; align-items: center; gap: 10px;';
                    item.innerHTML = `
                        <div style="min-width: 0; word-break: break-word;">
                            <div style="font-weight: bold; margin-bottom: 5px;">${icon} ${device.deviceName} ${isCurrent ? '(현재 기기)' : ''}</div>
                            <div style="font-size: 0.85rem; color: #ccc;">역할: ${roleText}</div>
                        </div>
                    `;
                    
                    const btnGroup = document.createElement('div');
                    btnGroup.style = 'display: flex; align-items: center; gap: 6px; flex-shrink: 0;';

                    // 현재 기기: 등록된 역할 화면으로 바로 이동하는 버튼
                    if (isCurrent && ROLE_ROUTE[device.deviceRole]) {
                        const enterBtn = document.createElement('button');
                        enterBtn.innerText = device.deviceRole === 'CAMERA' ? '송출 시작' : '뷰어 열기';
                        enterBtn.style = 'padding: 8px 12px; border: none; border-radius: 5px; background: #22c55e; color: white; cursor: pointer; font-weight: bold;';
                        enterBtn.onclick = () => {
                            window.location.href = ROLE_ROUTE[device.deviceRole].url;
                        };
                        btnGroup.appendChild(enterBtn);
                    }
                    // 다른 카메라일 경우 접속 버튼 추가
                    else if (device.deviceRole === 'CAMERA') {
                        const connectBtn = document.createElement('button');
                        connectBtn.innerText = 'CCTV 접속';
                        connectBtn.style = 'padding: 8px 12px; border: none; border-radius: 5px; background: #3b82f6; color: white; cursor: pointer; font-weight: bold;';
                        connectBtn.onclick = () => {
                            window.location.href = '/viewer?cameraId=' + encodeURIComponent(device.deviceId);
                        };
                        btnGroup.appendChild(connectBtn);
                    }

                    // 기기 삭제(등록 해제) 버튼
                    const deleteBtn = document.createElement('button');
                    deleteBtn.innerHTML = '<i class="fa-solid fa-trash"></i>';
                    deleteBtn.title = '기기 삭제';
                    deleteBtn.style = 'padding: 8px 10px; border: 1px solid rgba(239,68,68,0.5); border-radius: 5px; background: rgba(239,68,68,0.15); color: #f87171; cursor: pointer;';
                    deleteBtn.onclick = () => deleteDevice(apiHost, device);
                    btnGroup.appendChild(deleteBtn);

                    item.appendChild(btnGroup);
                    listContainer.appendChild(item);
                });
            }
        }).catch(err => console.error(err));

        // 카메라로 등록 (이미 카메라로 등록된 기기면 바로 송출 화면, 아니면 기기 추가 화면으로 이동)
        if (btnCamera) {
            btnCamera.addEventListener("click", function(e) {
                e.preventDefault();
                if (myDevice && myDevice.deviceRole === 'CAMERA') {
                    window.location.href = '/camera';
                    return;
                }
                window.location.href = '/add-camera';
            });
        }
        
        // 뷰어로 등록 (이미 뷰어로 등록된 기기면 이름 입력 없이 바로 뷰어 화면으로 이동)
        if (btnViewer) {
            btnViewer.addEventListener("click", function(e) {
                e.preventDefault();
                if (myDevice && myDevice.deviceRole === 'MONITOR') {
                    window.location.href = '/viewer';
                    return;
                }
                registerDevice(apiHost, "MONITOR", "/viewer");
            });
        }

    } else {
        if (logoutLink) logoutLink.style.display = 'none';
        if (loginLink) loginLink.style.display = 'inline-block';

        const requireLogin = function (e) {
            e.preventDefault();
            alert("로그인이 필요한 서비스입니다. 먼저 로그인을 진행해 주세요.");
            window.location.href = '/login';
        };

        if (btnCamera) btnCamera.addEventListener("click", requireLogin);
        if (btnViewer) btnViewer.addEventListener("click", requireLogin);
    }

    let isRegistering = false;

    async function submitDeviceRegistration(apiHost, deviceName, role, redirectUrl, forceReplace) {
        const res = await fetch(apiHost + '/api/devices', {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + token
            },
            body: JSON.stringify({
                deviceId: deviceId,
                deviceName: deviceName,
                deviceRole: role,
                forceReplace: forceReplace
            })
        });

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
                await submitDeviceRegistration(apiHost, deviceName, role, redirectUrl, true);
            }
            return;
        }

        alert(msg || "기기 등록에 실패했습니다.");
    }

    function registerDevice(apiHost, role, redirectUrl) {
        if (isRegistering) return;
        const input = prompt("이 기기의 이름을 입력하세요 (예: 내 핸드폰, 거실 CCTV)", "새 기기");
        if (!input || !input.trim()) return;

        isRegistering = true;
        submitDeviceRegistration(apiHost, input.trim(), role, redirectUrl, false)
            .catch(err => {
                console.error(err);
                alert("서버 연결 실패");
            })
            .finally(() => {
                isRegistering = false;
            });
    }

    function deleteDevice(apiHost, device) {
        if (!confirm(`'${device.deviceName}' 기기를 목록에서 삭제하시겠습니까?`)) return;

        fetch(apiHost + '/api/devices/delete', {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + token
            },
            body: JSON.stringify({ deviceId: device.deviceId })
        }).then(async res => {
            if (res.ok) {
                window.location.reload();
            } else {
                const msg = await res.text();
                alert(msg || "기기 삭제에 실패했습니다.");
            }
        }).catch(err => {
            console.error(err);
            alert("서버 연결 실패");
        });
    }

    if (logoutLink) {
        logoutLink.addEventListener("click", function (e) {
            e.preventDefault();
            localStorage.removeItem("jwtToken");
            alert("로그아웃 되었습니다.");
            window.location.reload();
        });
    }
});
