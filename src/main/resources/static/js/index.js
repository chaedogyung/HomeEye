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

        // 기기 목록 불러오기
        fetch(apiHost + '/api/devices', {
            method: 'GET',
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
                    item.style = 'padding: 15px; background: rgba(0,0,0,0.2); border-radius: 8px; color: white; display: flex; justify-content: space-between; align-items: center;';
                    item.innerHTML = `
                        <div>
                            <div style="font-weight: bold; margin-bottom: 5px;">${icon} ${device.deviceName} ${isCurrent ? '(현재 기기)' : ''}</div>
                            <div style="font-size: 0.85rem; color: #ccc;">역할: ${roleText}</div>
                        </div>
                    `;
                    
                    // 카메라일 경우 접속 버튼 추가
                    if (device.deviceRole === 'CAMERA' && !isCurrent) {
                        const connectBtn = document.createElement('button');
                        connectBtn.innerText = 'CCTV 접속';
                        connectBtn.style = 'padding: 8px 12px; border: none; border-radius: 5px; background: #3b82f6; color: white; cursor: pointer; font-weight: bold;';
                        connectBtn.onclick = () => {
                            window.location.href = '/viewer';
                        };
                        item.appendChild(connectBtn);
                    }
                    
                    listContainer.appendChild(item);
                });
            }
        }).catch(err => console.error(err));

        // 카메라로 등록 (기기 추가 화면으로 이동)
        if (btnCamera) {
            btnCamera.addEventListener("click", function(e) {
                e.preventDefault();
                window.location.href = '/add-camera';
            });
        }
        
        // 뷰어로 등록
        if (btnViewer) {
            btnViewer.addEventListener("click", function(e) {
                e.preventDefault();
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

    function registerDevice(apiHost, role, redirectUrl) {
        const deviceName = prompt("이 기기의 이름을 입력하세요 (예: 내 핸드폰, 거실 CCTV)", "새 기기");
        if (!deviceName) return;
        
        fetch(apiHost + '/api/devices', {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + token
            },
            body: JSON.stringify({
                deviceId: deviceId,
                deviceName: deviceName,
                deviceRole: role
            })
        }).then(res => {
            if (res.ok) {
                window.location.href = redirectUrl;
            } else {
                alert("기기 등록에 실패했습니다.");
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
