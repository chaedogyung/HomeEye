document.addEventListener("DOMContentLoaded", function () {
    const token = localStorage.getItem("jwtToken");
    if (!token) {
        alert("로그인이 필요합니다.");
        window.location.href = '/login';
        return;
    }

    let deviceId = localStorage.getItem("deviceId");
    if (!deviceId) {
        // Fallback if not created in index.js for some reason
        deviceId = 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function(c) {
            var r = Math.random() * 16 | 0, v = c == 'x' ? r : (r & 0x3 | 0x8);
            return v.toString(16);
        });
        localStorage.setItem("deviceId", deviceId);
    }

    const apiHost = 'http://' + window.location.hostname + ':8081';
    
    // 뷰어 목록 불러오기
    fetch(apiHost + '/api/devices/list', {
        method: 'POST',
        headers: {
            'Authorization': 'Bearer ' + token
        }
    }).then(res => {
        if(res.ok) return res.json();
        throw new Error("Failed to load devices");
    }).then(devices => {
        const listContainer = document.getElementById("viewerListContainer");
        const emptyMessage = document.getElementById("emptyViewerMessage");
        
        // 뷰어(MONITOR) 역할인 기기만 필터링
        const viewers = devices.filter(d => d.deviceRole === 'MONITOR');
        
        if (viewers.length > 0) {
            viewers.forEach(viewer => {
                const item = document.createElement('div');
                item.className = 'viewer-item';
                
                // CCTV 화면 썸네일 표시 (여기서는 플레이스홀더 UI로 구현)
                item.innerHTML = `
                    <div class="viewer-thumbnail">
                        <i class="fa-solid fa-video viewer-thumbnail-icon"></i>
                        <span class="viewer-thumbnail-badge">CCTV 화면 썸네일</span>
                    </div>
                    <div class="viewer-info">
                        <i class="fa-solid fa-mobile-screen-button viewer-icon"></i>
                        <span class="viewer-name">${viewer.deviceName}</span>
                    </div>
                `;
                
                listContainer.appendChild(item);
            });
        } else {
            emptyMessage.style.display = 'block';
        }
    }).catch(err => {
        console.error(err);
        const emptyMessage = document.getElementById("emptyViewerMessage");
        emptyMessage.innerText = '뷰어 목록을 불러오지 못했습니다.';
        emptyMessage.style.display = 'block';
    });

    // 기기 추가 처리
    const btnAddDevice = document.getElementById("btnAddDevice");
    btnAddDevice.addEventListener("click", function(e) {
        e.preventDefault();
        const deviceNameInput = document.getElementById("deviceName");
        let deviceName = deviceNameInput.value.trim();
        
        if (!deviceName) {
            deviceName = "새 카메라 기기";
        }
        
        // CAMERA 역할로 등록
        fetch(apiHost + '/api/devices', {
            method: 'POST',
            headers: {
                'Content-Type': 'application/json',
                'Authorization': 'Bearer ' + token
            },
            body: JSON.stringify({
                deviceId: deviceId,
                deviceName: deviceName,
                deviceRole: "CAMERA"
            })
        }).then(async res => {
            if (res.ok) {
                // 성공 시 실제 카메라 뷰어 페이지로 리다이렉트
                window.location.href = '/camera';
            } else {
                const errorText = await res.text();
                alert("기기 등록에 실패했습니다. 사유: " + errorText);
            }
        }).catch(err => {
            console.error(err);
            alert("서버 연결 실패");
        });
    });
});
