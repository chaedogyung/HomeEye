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
    const btnStopCamera = document.getElementById("btnStopCamera"); // 추가된 정지 버튼

    let currentStream = null;
    let useFrontCamera = true; // 기본은 전면 카메라 (테스트용)
    
    // WebRTC & WebSocket 관련 변수
    let signalingSocket;
    let peerConnection;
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

    // 3. 시그널링 서버(WebSocket) 연결
    function connectSignalingServer() {
        // 토큰에서 roomId(이메일) 추출
        let roomId = "default";
        try {
            const payload = JSON.parse(atob(token.split('.')[1]));
            roomId = payload.sub;
        } catch (e) {
            console.error("토큰 파싱 실패", e);
        }

        const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        signalingSocket = new WebSocket(protocol + '//' + window.location.host + '/signaling?roomId=' + encodeURIComponent(roomId));

        signalingSocket.onopen = () => {
            console.log("WebSocket connected!");
            signalingSocket.send(JSON.stringify({ type: "camera_ready" }));
        };

        signalingSocket.onmessage = async (event) => {
            const message = JSON.parse(event.data);
            
            if (message.type === 'viewer_ready') {
                console.log("뷰어가 접속했습니다. Offer를 생성합니다.");
                createOffer();
            } else if (message.type === 'offer') {
                console.log("뷰어로부터 Offer를 받았습니다. Answer를 생성합니다.");
                await peerConnection.setRemoteDescription(new RTCSessionDescription(message.sdp));
                const answer = await peerConnection.createAnswer();
                await peerConnection.setLocalDescription(answer);
                
                signalingSocket.send(JSON.stringify({
                    type: "answer",
                    sdp: peerConnection.localDescription
                }));
            } else if (message.type === 'answer') {
                console.log("뷰어로부터 Answer를 받았습니다.");
                await peerConnection.setRemoteDescription(new RTCSessionDescription(message.sdp));
            } else if (message.type === 'candidate') {
                if (peerConnection) {
                    await peerConnection.addIceCandidate(new RTCIceCandidate(message.candidate));
                }
            }
        };

        signalingSocket.onclose = () => {
            console.log("WebSocket disconnected.");
            statusBadge.style.display = 'none';
        };
    }

    // 4. WebRTC PeerConnection 초기화
    function initPeerConnection() {
        if (peerConnection) {
            peerConnection.close();
        }
        peerConnection = new RTCPeerConnection(iceServers);

        // ICE Candidate 수집 시 시그널링 서버로 전송
        peerConnection.onicecandidate = (event) => {
            if (event.candidate) {
                signalingSocket.send(JSON.stringify({
                    type: "candidate",
                    candidate: event.candidate
                }));
            }
        };

        // 뷰어로부터 수신된 오디오 트랙 처리
        peerConnection.ontrack = (event) => {
            console.log("뷰어로부터 스트림 트랙 수신됨");
            const remoteAudio = document.getElementById("remoteAudio");
            if (!remoteAudio) {
                const audioEl = document.createElement("audio");
                audioEl.id = "remoteAudio";
                audioEl.autoplay = true;
                document.body.appendChild(audioEl);
                audioEl.srcObject = event.streams[0];
            } else if (remoteAudio.srcObject !== event.streams[0]) {
                remoteAudio.srcObject = event.streams[0];
            }
        };

        // 로컬 비디오/오디오 스트림 트랙 추가
        if (currentStream) {
            currentStream.getTracks().forEach(track => {
                peerConnection.addTrack(track, currentStream);
            });
        }
    }

    // 5. Offer 생성 및 전송
    async function createOffer() {
        if (!peerConnection) {
            initPeerConnection();
        }
        const offer = await peerConnection.createOffer();
        await peerConnection.setLocalDescription(offer);
        
        signalingSocket.send(JSON.stringify({
            type: "offer",
            sdp: peerConnection.localDescription
        }));
    }

    // 6. 카메라 스트림 시작 함수
    async function startCamera() {
        if (currentStream) {
            currentStream.getTracks().forEach(track => track.stop());
        }

        // 보안 컨텍스트(HTTPS 또는 localhost)가 아닌 경우 mediaDevices가 undefined입니다.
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

        try {
            currentStream = await navigator.mediaDevices.getUserMedia(constraints);
            videoElement.srcObject = currentStream;
            
            errorMessage.style.display = 'none';
            videoElement.style.display = 'block';
            statusBadge.style.display = 'flex';
            statusBadge.innerHTML = '<i class="fa-solid fa-circle" style="color:red;"></i> 송출 중';

            console.log("카메라 스트리밍이 정상적으로 시작되었습니다.");

            initPeerConnection();
            if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
                connectSignalingServer();
            }

        } catch (error) {
            console.error("카메라 접근 오류:", error);
            
            // 혹시 특정 해상도나 방향이 지원되지 않아 실패한 경우를 위한 안전 장치(Fallback)
            try {
                console.log("기본 설정으로 카메라 재시도 중...");
                currentStream = await navigator.mediaDevices.getUserMedia({ video: true, audio: true });
                videoElement.srcObject = currentStream;
                
                errorMessage.style.display = 'none';
                videoElement.style.display = 'block';
                statusBadge.style.display = 'flex';
                statusBadge.innerHTML = '<i class="fa-solid fa-circle" style="color:red;"></i> 송출 중';
                
                initPeerConnection();
                if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
                    connectSignalingServer();
                }
            } catch (fallbackError) {
                console.error("기본 설정 카메라 재시도 실패:", fallbackError);
                videoElement.style.display = 'none';
                statusBadge.style.display = 'none';
                errorMessage.style.display = 'block';
                errorMessage.innerHTML = "카메라를 켤 수 없습니다. 권한을 허용했는지 확인하거나 다른 기기를 사용해주세요.";
            }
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
            if (peerConnection) {
                peerConnection.close();
            }
            if (signalingSocket) {
                signalingSocket.close();
            }
            window.location.href = '/'; // 메인으로 이동
        });
    }

    // 9. 페이지 이탈 시 정리
    window.addEventListener("beforeunload", function() {
        if (currentStream) {
            currentStream.getTracks().forEach(track => track.stop());
        }
        if (peerConnection) peerConnection.close();
        if (signalingSocket) signalingSocket.close();
    });

    // 앱 시작: 카메라 즉시 켜기
    startCamera();
});
