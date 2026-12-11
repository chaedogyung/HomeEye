document.addEventListener("DOMContentLoaded", function () {
    
    // 1. 보안 체크: 로그인(토큰) 확인
    const token = localStorage.getItem("jwtToken");
    if (!token) {
        alert("비정상적인 접근입니다. 로그인이 필요합니다.");
        window.location.href = '/login';
        return; // 이하 로직 실행 중단
    }

    // 이 화면을 벗어나 메인으로 돌아갔을 때 자동 진입이 다시 일어나지 않도록 표시
    sessionStorage.setItem("skipAutoEnter", "1");

    // 2. HTML 요소 가져오기
    const videoElement = document.getElementById("cameraFeed");
    const errorMessage = document.getElementById("errorMessage");
    const statusBadge = document.getElementById("statusBadge");
    const btnSwitchCamera = document.getElementById("btnSwitchCamera");
    const btnStopCamera = document.getElementById("btnStopCamera");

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

    let deviceName = "카메라";
    let currentStream = null;
    let useFrontCamera = true; // 기본은 전면 카메라 (테스트용)

    // WebRTC & WebSocket 관련 변수 (뷰어별 1:1 PeerConnection 관리)
    let signalingSocket = null;
    const peerConnections = new Map(); // viewerDeviceId -> RTCPeerConnection
    const pendingCandidates = new Map(); // viewerDeviceId -> RTCIceCandidateInit[]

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

    // 현재 기기의 등록 이름 조회 (실패해도 기본값으로 진행)
    async function loadDeviceName() {
        const apiHost = 'http://' + window.location.hostname + ':8081';
        try {
            const res = await fetch(apiHost + '/api/devices/' + encodeURIComponent(deviceId), {
                method: 'GET',
                headers: { 'Authorization': 'Bearer ' + token }
            });
            if (res.ok) {
                const data = await res.json();
                if (data && data.deviceName) {
                    deviceName = data.deviceName;
                }
            }
        } catch (e) {
            console.warn("기기 이름 조회 실패, 기본 이름 사용:", e);
        }
    }

    function sendSignal(payload) {
        if (signalingSocket && signalingSocket.readyState === WebSocket.OPEN) {
            signalingSocket.send(JSON.stringify(payload));
        }
    }

    // 3. 시그널링 서버(WebSocket) 연결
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
            role: 'CAMERA',
            deviceName: deviceName
        });
        signalingSocket = new WebSocket(protocol + '//' + window.location.host + '/signaling?' + qs.toString());

        signalingSocket.onopen = () => {
            console.log("WebSocket connected as CAMERA:", deviceId, deviceName);
        };

        signalingSocket.onmessage = async (event) => {
            const message = JSON.parse(event.data);
            const viewerId = message.fromDeviceId;
            if (!viewerId) return;

            if (message.type === 'viewer_ready') {
                console.log("뷰어 접속 감지:", viewerId);
                await createOfferForViewer(viewerId);
            } else if (message.type === 'offer') {
                // 뷰어에서 마이크 활성화 등으로 재협상 Offer를 보낸 경우
                console.log("뷰어로부터 재협상 Offer 수신:", viewerId);
                const pc = peerConnections.get(viewerId) || createPeerConnection(viewerId);
                await pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                await flushPendingCandidates(viewerId, pc);
                const answer = await pc.createAnswer();
                await pc.setLocalDescription(answer);

                sendSignal({
                    type: "answer",
                    targetDeviceId: viewerId,
                    sdp: pc.localDescription
                });
            } else if (message.type === 'answer') {
                console.log("뷰어로부터 Answer 수신:", viewerId);
                const pc = peerConnections.get(viewerId);
                if (pc) {
                    await pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                    await flushPendingCandidates(viewerId, pc);
                }
            } else if (message.type === 'candidate') {
                const pc = peerConnections.get(viewerId);
                if (pc && pc.remoteDescription) {
                    try {
                        await pc.addIceCandidate(new RTCIceCandidate(message.candidate));
                    } catch (err) {
                        console.error("ICE Candidate 추가 실패:", err);
                    }
                } else {
                    const queue = pendingCandidates.get(viewerId) || [];
                    queue.push(message.candidate);
                    pendingCandidates.set(viewerId, queue);
                }
            } else if (message.type === 'viewer_disconnected') {
                console.log("뷰어 연결 종료:", viewerId);
                closePeerConnection(viewerId);
            }
        };

        signalingSocket.onclose = () => {
            console.log("WebSocket disconnected.");
            statusBadge.style.display = 'none';
        };
    }

    async function flushPendingCandidates(viewerId, pc) {
        const queue = pendingCandidates.get(viewerId);
        if (!queue || queue.length === 0) return;
        pendingCandidates.delete(viewerId);
        for (const candidate of queue) {
            try {
                await pc.addIceCandidate(new RTCIceCandidate(candidate));
            } catch (err) {
                console.error("대기중 ICE Candidate 추가 실패:", err);
            }
        }
    }

    // 4. 특정 뷰어용 WebRTC PeerConnection 생성
    function createPeerConnection(viewerId) {
        closePeerConnection(viewerId);

        const pc = new RTCPeerConnection(iceServers);
        peerConnections.set(viewerId, pc);

        pc.onicecandidate = (event) => {
            if (event.candidate) {
                sendSignal({
                    type: "candidate",
                    targetDeviceId: viewerId,
                    candidate: event.candidate
                });
            }
        };

        // 뷰어로부터 수신된 오디오 트랙 처리 (양방향 말하기)
        pc.ontrack = (event) => {
            console.log("뷰어로부터 오디오 트랙 수신:", viewerId);
            const audioId = "remoteAudio-" + viewerId;
            let remoteAudio = document.getElementById(audioId);
            if (!remoteAudio) {
                remoteAudio = document.createElement("audio");
                remoteAudio.id = audioId;
                remoteAudio.autoplay = true;
                document.body.appendChild(remoteAudio);
            }
            if (remoteAudio.srcObject !== event.streams[0]) {
                remoteAudio.srcObject = event.streams[0];
            }
        };

        pc.onconnectionstatechange = () => {
            console.log(`Viewer(${viewerId}) connection state:`, pc.connectionState);
            if (pc.connectionState === 'failed' || pc.connectionState === 'closed') {
                closePeerConnection(viewerId);
            }
        };

        if (currentStream) {
            currentStream.getTracks().forEach(track => {
                pc.addTrack(track, currentStream);
            });
        }

        return pc;
    }

    function closePeerConnection(viewerId) {
        const pc = peerConnections.get(viewerId);
        if (pc) {
            pc.close();
            peerConnections.delete(viewerId);
        }
        pendingCandidates.delete(viewerId);
        const remoteAudio = document.getElementById("remoteAudio-" + viewerId);
        if (remoteAudio) {
            remoteAudio.srcObject = null;
            remoteAudio.remove();
        }
    }

    function closeAllPeerConnections() {
        for (const viewerId of Array.from(peerConnections.keys())) {
            closePeerConnection(viewerId);
        }
    }

    // 5. 특정 뷰어에게 Offer 생성 및 전송
    async function createOfferForViewer(viewerId) {
        if (!currentStream) return;
        const pc = createPeerConnection(viewerId);
        const offer = await pc.createOffer();
        await pc.setLocalDescription(offer);

        sendSignal({
            type: "offer",
            targetDeviceId: viewerId,
            deviceName: deviceName,
            sdp: pc.localDescription
        });
    }

    // 카메라 전환 시 기존 연결된 모든 뷰어의 트랙을 끊김 없이 교체
    function replaceTracksForAllPeers(newStream) {
        const newVideoTrack = newStream.getVideoTracks()[0];
        const newAudioTrack = newStream.getAudioTracks()[0];

        peerConnections.forEach((pc) => {
            pc.getSenders().forEach((sender) => {
                if (!sender.track) return;
                if (sender.track.kind === 'video' && newVideoTrack) {
                    sender.replaceTrack(newVideoTrack);
                } else if (sender.track.kind === 'audio' && newAudioTrack) {
                    sender.replaceTrack(newAudioTrack);
                }
            });
        });
    }

    // 6. 카메라 스트림 시작 함수
    async function startCamera() {
        const prevStream = currentStream;

        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
            alert("카메라 접근 불가: 현재 환경(HTTP)에서는 보안 정책상 카메라를 켤 수 없습니다.\n\n해결 방법: PC는 localhost로 접속하시고, 스마트폰은 ngrok 등의 HTTPS 터널링을 이용하거나 크롬 브라우저 설정(chrome://flags/#unsafely-treat-insecure-origin-as-secure)에서 현재 IP를 안전한 사이트로 추가해 주세요.");
            videoElement.style.display = 'none';
            statusBadge.style.display = 'none';
            errorMessage.style.display = 'block';
            errorMessage.innerHTML = "보안 환경(HTTPS)이 아니어서 카메라가 차단되었습니다.";
            return;
        }

        const constraints = {
            video: {
                facingMode: useFrontCamera ? "user" : "environment",
                width: { ideal: 1280 },
                height: { ideal: 720 }
            },
            audio: true
        };

        let newStream = null;
        try {
            newStream = await navigator.mediaDevices.getUserMedia(constraints);
        } catch (error) {
            console.error("카메라 접근 오류:", error);
            try {
                console.log("기본 설정으로 카메라 재시도 중...");
                newStream = await navigator.mediaDevices.getUserMedia({ video: true, audio: true });
            } catch (fallbackError) {
                console.error("기본 설정 카메라 재시도 실패:", fallbackError);
                videoElement.style.display = 'none';
                statusBadge.style.display = 'none';
                errorMessage.style.display = 'block';
                errorMessage.innerHTML = "카메라를 켤 수 없습니다. 권한을 허용했는지 확인하거나 다른 기기를 사용해주세요.";
                return;
            }
        }

        currentStream = newStream;
        videoElement.srcObject = currentStream;

        errorMessage.style.display = 'none';
        videoElement.style.display = 'block';
        statusBadge.style.display = 'flex';
        statusBadge.innerHTML = '<i class="fa-solid fa-circle" style="color:red;"></i> 송출 중';

        if (peerConnections.size > 0) {
            replaceTracksForAllPeers(currentStream);
        }

        if (prevStream) {
            prevStream.getTracks().forEach(track => track.stop());
        }

        console.log("카메라 스트리밍이 정상적으로 시작되었습니다.");

        if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
            connectSignalingServer();
        }
    }

    // 7. 카메라 전환 버튼
    if (btnSwitchCamera) {
        btnSwitchCamera.addEventListener("click", function() {
            useFrontCamera = !useFrontCamera;
            startCamera();
        });
    }

    // 8. 카메라 정지 버튼
    if (btnStopCamera) {
        btnStopCamera.addEventListener("click", function() {
            if (currentStream) {
                currentStream.getTracks().forEach(track => track.stop());
                videoElement.srcObject = null;
            }
            closeAllPeerConnections();
            if (signalingSocket) {
                signalingSocket.close();
            }
            window.location.href = '/';
        });
    }

    // 9. 페이지 이탈 시 정리
    window.addEventListener("beforeunload", function() {
        if (currentStream) {
            currentStream.getTracks().forEach(track => track.stop());
        }
        closeAllPeerConnections();
        if (signalingSocket) signalingSocket.close();
    });

    // 기기 이름 로드 후 카메라 즉시 켜기
    loadDeviceName().finally(() => {
        startCamera();
    });
});

