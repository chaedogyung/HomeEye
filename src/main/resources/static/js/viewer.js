document.addEventListener("DOMContentLoaded", function () {
    
    // 1. 보안 체크: 로그인(토큰) 확인
    const token = localStorage.getItem("jwtToken");
    if (!token) {
        alert("비정상적인 접근입니다. 로그인이 필요합니다.");
        window.location.href = '/login';
        return;
    }

    // 이 화면을 벗어나 메인으로 돌아갔을 때 자동 진입이 다시 일어나지 않도록 표시
    sessionStorage.setItem("skipAutoEnter", "1");

    // 2. HTML 요소 가져오기
    const cameraGrid = document.getElementById("cameraGrid");
    const infoMessage = document.getElementById("infoMessage");
    const infoText = document.getElementById("infoText");
    const loader = document.getElementById("loader");
    const statusBadge = document.getElementById("statusBadge");
    const btnDisconnect = document.getElementById("btnDisconnect");
    const btnShowAll = document.getElementById("btnShowAll");

    function generateUUID() {
        return 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, function(c) {
            const r = Math.random() * 16 | 0;
            const v = c === 'x' ? r : (r & 0x3 | 0x8);
            return v.toString(16);
        });
    }

    let deviceId = localStorage.getItem("deviceId");
    if (!deviceId) {
        deviceId = generateUUID();
        localStorage.setItem("deviceId", deviceId);
    }

    // 특정 카메라로 바로 진입한 경우(?cameraId=...) 해당 카메라에 초기 포커스
    const urlParams = new URLSearchParams(window.location.search);
    let initialFocusCameraId = urlParams.get("cameraId");
    let focusedCameraId = null;

    let signalingSocket = null;
    // cameraDeviceId -> { deviceId, deviceName, pc, pendingCandidates, localAudioStream, connected, els }
    const peers = new Map();

    const iceServers = {
        iceServers: [
            { urls: 'stun:stun.l.google.com:19302' },
            { urls: 'stun:stun1.l.google.com:19302' },
            {
                urls: 'turn:openrelay.metered.ca:80',
                username: 'openrelayproject',
                credential: 'openrelayproject'
            }
        ]
    };

    function sendSignal(payload) {
        if (signalingSocket && signalingSocket.readyState === WebSocket.OPEN) {
            signalingSocket.send(JSON.stringify(payload));
        }
    }

    // 그리드 레이아웃 및 상단 상태 뱃지 갱신
    function updateLayoutAndStatus() {
        const total = peers.size;
        let connectedCount = 0;
        peers.forEach(p => {
            if (p.connected) connectedCount++;
        });

        if (total === 0) {
            cameraGrid.style.display = 'none';
            infoMessage.style.display = 'flex';
            loader.style.display = 'block';
            infoText.textContent = "CCTV 카메라 연결을 기다리는 중...";
            setFocusedCamera(null);

            statusBadge.className = 'status-badge connecting';
            statusBadge.innerHTML = '<i class="fa-solid fa-circle-notch fa-spin"></i> 연결 대기중';
            return;
        }

        infoMessage.style.display = 'none';
        cameraGrid.style.display = 'grid';
        cameraGrid.dataset.count = total <= 4 ? String(total) : 'many';

        if (focusedCameraId && !peers.has(focusedCameraId)) {
            setFocusedCamera(null);
        }

        if (connectedCount > 0) {
            statusBadge.className = 'status-badge';
            statusBadge.innerHTML = `<i class="fa-solid fa-circle"></i> ${connectedCount}대 실시간 연결`;
        } else {
            statusBadge.className = 'status-badge connecting';
            statusBadge.innerHTML = `<i class="fa-solid fa-circle-notch fa-spin"></i> ${total}대 연결 중`;
        }
    }

    function setFocusedCamera(cameraId) {
        focusedCameraId = cameraId;
        peers.forEach((peer, id) => {
            const isFocused = id === focusedCameraId;
            peer.els.card.classList.toggle('focused', isFocused);
            peer.els.btnExpand.innerHTML = isFocused
                ? '<i class="fa-solid fa-compress"></i>'
                : '<i class="fa-solid fa-expand"></i>';
            peer.els.btnExpand.title = isFocused ? '분할 화면으로 돌아가기' : '전체 화면으로 확대';
        });

        if (focusedCameraId) {
            cameraGrid.classList.add('focused-mode');
            if (btnShowAll) btnShowAll.style.display = 'flex';
        } else {
            cameraGrid.classList.remove('focused-mode');
            if (btnShowAll) btnShowAll.style.display = 'none';
        }
    }

    // 카메라 카드 DOM 생성 또는 기존 엔트리 반환
    function ensureCameraEntry(cameraId, deviceName) {
        let entry = peers.get(cameraId);
        if (entry) {
            if (deviceName && deviceName !== entry.deviceName) {
                entry.deviceName = deviceName;
                entry.els.nameEl.textContent = deviceName;
            }
            return entry;
        }

        const displayName = deviceName || "카메라";

        const card = document.createElement('div');
        card.className = 'camera-card';
        card.dataset.cameraId = cameraId;

        const video = document.createElement('video');
        video.autoplay = true;
        video.playsInline = true;
        // 다중 자동재생 차단 및 하울링 방지를 위해 기본 음소거
        video.muted = true;

        const loadingEl = document.createElement('div');
        loadingEl.className = 'card-loading';
        loadingEl.innerHTML = '<div class="loader small"></div><span>영상 연결 중...</span>';

        const header = document.createElement('div');
        header.className = 'card-header';

        const label = document.createElement('div');
        label.className = 'camera-label';

        const dotEl = document.createElement('span');
        dotEl.className = 'live-dot';

        const nameEl = document.createElement('span');
        nameEl.textContent = displayName;

        label.appendChild(dotEl);
        label.appendChild(nameEl);

        const stateEl = document.createElement('span');
        stateEl.className = 'card-state-text';
        stateEl.textContent = '연결 중';

        header.appendChild(label);
        header.appendChild(stateEl);

        const controls = document.createElement('div');
        controls.className = 'card-controls';

        // 스피커(음소거 해제/설정) 버튼
        const btnMute = document.createElement('button');
        btnMute.className = 'card-icon-btn';
        btnMute.title = '소리 켜기';
        btnMute.innerHTML = '<i class="fa-solid fa-volume-xmark"></i>';
        btnMute.addEventListener('click', () => {
            video.muted = !video.muted;
            if (video.muted) {
                btnMute.innerHTML = '<i class="fa-solid fa-volume-xmark"></i>';
                btnMute.title = '소리 켜기';
                btnMute.classList.remove('active');
            } else {
                btnMute.innerHTML = '<i class="fa-solid fa-volume-high"></i>';
                btnMute.title = '음소거';
                btnMute.classList.add('active');
                video.play().catch(() => {});
            }
        });

        // 양방향 마이크 버튼 (이 카메라에만 음성 전송)
        const btnMic = document.createElement('button');
        btnMic.className = 'card-icon-btn';
        btnMic.title = '이 카메라에 말하기';
        btnMic.innerHTML = '<i class="fa-solid fa-microphone-slash"></i>';
        btnMic.addEventListener('click', () => toggleMicForCamera(cameraId));

        // 확대/분할 전환 버튼
        const btnExpand = document.createElement('button');
        btnExpand.className = 'card-icon-btn';
        btnExpand.title = '전체 화면으로 확대';
        btnExpand.innerHTML = '<i class="fa-solid fa-expand"></i>';
        btnExpand.addEventListener('click', () => {
            if (focusedCameraId === cameraId) {
                setFocusedCamera(null);
            } else {
                setFocusedCamera(cameraId);
            }
        });

        controls.appendChild(btnMute);
        controls.appendChild(btnMic);
        controls.appendChild(btnExpand);

        card.appendChild(video);
        card.appendChild(loadingEl);
        card.appendChild(header);
        card.appendChild(controls);

        cameraGrid.appendChild(card);

        entry = {
            deviceId: cameraId,
            deviceName: displayName,
            pc: null,
            pendingCandidates: [],
            localAudioStream: null,
            connected: false,
            els: { card, video, loadingEl, dotEl, stateEl, nameEl, btnMute, btnMic, btnExpand }
        };
        peers.set(cameraId, entry);

        if (initialFocusCameraId && initialFocusCameraId === cameraId) {
            initialFocusCameraId = null;
            setFocusedCamera(cameraId);
        }

        updateLayoutAndStatus();
        return entry;
    }

    // 3. 특정 카메라용 WebRTC PeerConnection 초기화
    function initPeerConnection(cameraId, deviceName) {
        const entry = ensureCameraEntry(cameraId, deviceName);

        if (entry.pc) {
            entry.pc.close();
        }
        entry.pendingCandidates = [];

        const pc = new RTCPeerConnection(iceServers);
        entry.pc = pc;

        pc.ontrack = (event) => {
            console.log(`원격 스트림 수신 (${cameraId}):`, event.track.kind);
            const stream = event.streams[0];
            if (stream && entry.els.video.srcObject !== stream) {
                entry.els.video.srcObject = stream;
                entry.els.video.play().catch(err => console.warn("자동 재생 재시도 필요:", err));
            }
            entry.connected = true;
            entry.els.loadingEl.style.display = 'none';
            entry.els.dotEl.className = 'live-dot connected';
            entry.els.stateEl.textContent = 'LIVE';
            updateLayoutAndStatus();
        };

        pc.onicecandidate = (event) => {
            if (event.candidate) {
                sendSignal({
                    type: "candidate",
                    targetDeviceId: cameraId,
                    candidate: event.candidate
                });
            }
        };

        pc.onconnectionstatechange = () => {
            console.log(`Camera(${cameraId}) state:`, pc.connectionState);
            if (pc.connectionState === 'connected') {
                entry.connected = true;
                entry.els.loadingEl.style.display = 'none';
                entry.els.dotEl.className = 'live-dot connected';
                entry.els.stateEl.textContent = 'LIVE';
                updateLayoutAndStatus();
            } else if (pc.connectionState === 'disconnected' || pc.connectionState === 'failed') {
                entry.connected = false;
                entry.els.dotEl.className = 'live-dot error';
                entry.els.stateEl.textContent = '연결 끊김';
                updateLayoutAndStatus();
            }
        };

        return entry;
    }

    async function flushPendingCandidates(entry) {
        if (!entry || !entry.pc || entry.pendingCandidates.length === 0) return;
        const queue = entry.pendingCandidates.splice(0);
        for (const candidate of queue) {
            try {
                await entry.pc.addIceCandidate(new RTCIceCandidate(candidate));
            } catch (err) {
                console.error(`대기중 ICE Candidate 추가 실패 (${entry.deviceId}):`, err);
            }
        }
    }

    function removeCamera(cameraId) {
        const entry = peers.get(cameraId);
        if (!entry) return;

        if (entry.localAudioStream) {
            entry.localAudioStream.getTracks().forEach(t => t.stop());
        }
        if (entry.pc) {
            entry.pc.close();
        }
        entry.els.video.srcObject = null;
        entry.els.card.remove();
        peers.delete(cameraId);

        updateLayoutAndStatus();
    }

    function closeAllPeers() {
        for (const cameraId of Array.from(peers.keys())) {
            removeCamera(cameraId);
        }
    }

    // 특정 카메라와의 양방향 마이크 토글
    async function toggleMicForCamera(cameraId) {
        const entry = peers.get(cameraId);
        if (!entry || !entry.pc) return;

        if (!entry.localAudioStream) {
            if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
                alert("현재 환경(HTTP)에서는 보안 정책상 마이크를 사용할 수 없습니다.");
                return;
            }
            try {
                entry.localAudioStream = await navigator.mediaDevices.getUserMedia({ audio: true });
                const audioTrack = entry.localAudioStream.getAudioTracks()[0];
                entry.pc.addTrack(audioTrack, entry.localAudioStream);

                entry.els.btnMic.innerHTML = '<i class="fa-solid fa-microphone"></i>';
                entry.els.btnMic.classList.add('active');
                entry.els.btnMic.title = '마이크 끄기';

                const offer = await entry.pc.createOffer();
                await entry.pc.setLocalDescription(offer);
                sendSignal({
                    type: "offer",
                    targetDeviceId: cameraId,
                    sdp: entry.pc.localDescription
                });
            } catch (err) {
                console.error("마이크 접근 오류:", err);
                alert("마이크를 사용할 수 없거나 권한이 거부되었습니다.");
            }
        } else {
            const audioTrack = entry.localAudioStream.getAudioTracks()[0];
            audioTrack.enabled = !audioTrack.enabled;
            if (audioTrack.enabled) {
                entry.els.btnMic.innerHTML = '<i class="fa-solid fa-microphone"></i>';
                entry.els.btnMic.classList.add('active');
                entry.els.btnMic.title = '마이크 끄기';
            } else {
                entry.els.btnMic.innerHTML = '<i class="fa-solid fa-microphone-slash"></i>';
                entry.els.btnMic.classList.remove('active');
                entry.els.btnMic.title = '이 카메라에 말하기';
            }
        }
    }

    // 4. 시그널링 서버(WebSocket) 연결
    function connectSignalingServer() {
        let roomId = "default";
        try {
            const payload = JSON.parse(atob(token.split('.')[1]));
            roomId = payload.sub;
        } catch (e) {
            console.error("토큰 파싱 실패", e);
        }

        const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        const qs = new URLSearchParams({
            roomId: roomId,
            deviceId: deviceId,
            role: 'VIEWER'
        });
        signalingSocket = new WebSocket(protocol + '//' + window.location.host + '/signaling?' + qs.toString());

        signalingSocket.onopen = () => {
            console.log("WebSocket connected as VIEWER:", deviceId);
        };

        signalingSocket.onmessage = async (event) => {
            const message = JSON.parse(event.data);

            if (message.type === 'camera_list') {
                // 이미 온라인 상태인 카메라들의 카드를 미리 표시 (서버가 각 카메라에 viewer_ready를 이미 전달함)
                if (Array.isArray(message.cameras)) {
                    message.cameras.forEach(cam => {
                        if (cam.deviceId) {
                            ensureCameraEntry(cam.deviceId, cam.deviceName);
                        }
                    });
                }
                return;
            }

            const cameraId = message.fromDeviceId;
            if (!cameraId) return;

            if (message.type === 'camera_ready') {
                console.log("새 카메라 접속 감지:", cameraId, message.deviceName);
                ensureCameraEntry(cameraId, message.deviceName);
                // 이 특정 카메라에게만 뷰어 준비 신호를 보내 Offer 요청
                sendSignal({
                    type: "viewer_ready",
                    targetDeviceId: cameraId
                });
            } else if (message.type === 'offer') {
                console.log("카메라로부터 Offer 수신:", cameraId);
                const entry = initPeerConnection(cameraId, message.deviceName);
                await entry.pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                await flushPendingCandidates(entry);

                const answer = await entry.pc.createAnswer();
                await entry.pc.setLocalDescription(answer);

                sendSignal({
                    type: "answer",
                    targetDeviceId: cameraId,
                    sdp: entry.pc.localDescription
                });
            } else if (message.type === 'answer') {
                console.log("카메라로부터 재협상 Answer 수신:", cameraId);
                const entry = peers.get(cameraId);
                if (entry && entry.pc) {
                    await entry.pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                    await flushPendingCandidates(entry);
                }
            } else if (message.type === 'candidate') {
                const entry = peers.get(cameraId);
                if (entry && entry.pc && entry.pc.remoteDescription) {
                    try {
                        await entry.pc.addIceCandidate(new RTCIceCandidate(message.candidate));
                    } catch (err) {
                        console.error(`ICE Candidate 추가 실패 (${cameraId}):`, err);
                    }
                } else if (entry) {
                    entry.pendingCandidates.push(message.candidate);
                }
            } else if (message.type === 'camera_disconnected') {
                console.log("카메라 송출 종료:", cameraId);
                removeCamera(cameraId);
            }
        };

        signalingSocket.onclose = () => {
            console.log("WebSocket disconnected.");
            statusBadge.className = 'status-badge disconnected';
            statusBadge.innerHTML = '<i class="fa-solid fa-circle-exclamation"></i> 서버 연결 끊김';
        };
    }

    // 5. 전체 분할 보기 버튼
    if (btnShowAll) {
        btnShowAll.addEventListener("click", () => {
            setFocusedCamera(null);
        });
    }

    // 6. 전체 종료 버튼
    if (btnDisconnect) {
        btnDisconnect.addEventListener("click", function() {
            closeAllPeers();
            if (signalingSocket) signalingSocket.close();
            window.location.href = '/';
        });
    }

    // 페이지 이탈 시 정리
    window.addEventListener("beforeunload", function() {
        closeAllPeers();
        if (signalingSocket) signalingSocket.close();
    });

    // 페이지 시작 시 시그널링 서버 연결
    connectSignalingServer();
});

