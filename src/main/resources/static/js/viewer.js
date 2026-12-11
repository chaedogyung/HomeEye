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
    const remoteVideo = document.getElementById("remoteFeed");
    const infoMessage = document.getElementById("infoMessage");
    const infoText = document.getElementById("infoText");
    const loader = document.getElementById("loader");
    const statusBadge = document.getElementById("statusBadge");
    const controlsArea = document.getElementById("controlsArea");
    const btnDisconnect = document.getElementById("btnDisconnect");
    const btnMic = document.getElementById("btnMic");
    let localAudioStream = null;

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

    // 3. WebRTC PeerConnection 초기화
    function initPeerConnection() {
        if (peerConnection) {
            peerConnection.close();
        }
        peerConnection = new RTCPeerConnection(iceServers);

        // 원격 스트림이 들어오면 비디오 태그에 연결
        peerConnection.ontrack = (event) => {
            console.log("원격 스트림 트랙 수신됨");
            if (remoteVideo.srcObject !== event.streams[0]) {
                remoteVideo.srcObject = event.streams[0];
                
                // 화면 표시 처리
                infoMessage.style.display = 'none';
                remoteVideo.style.display = 'block';
                controlsArea.style.display = 'flex';
                
                statusBadge.className = 'status-badge';
                statusBadge.innerHTML = '<i class="fa-solid fa-circle"></i> 연결됨';
            }
        };

        // ICE Candidate 수집 시 시그널링 서버로 전송
        peerConnection.onicecandidate = (event) => {
            if (event.candidate) {
                signalingSocket.send(JSON.stringify({
                    type: "candidate",
                    candidate: event.candidate
                }));
            }
        };
        
        peerConnection.onconnectionstatechange = (event) => {
            console.log("Connection state:", peerConnection.connectionState);
            if (peerConnection.connectionState === 'disconnected' || peerConnection.connectionState === 'failed') {
                handleDisconnect();
            }
        };
    }

    // 4. 시그널링 서버(WebSocket) 연결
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
            // 뷰어가 접속했음을 알림 (카메라 측에서 Offer를 생성하게 됨)
            signalingSocket.send(JSON.stringify({ type: "viewer_ready" }));
        };

        signalingSocket.onmessage = async (event) => {
            const message = JSON.parse(event.data);
            
            if (message.type === 'camera_ready') {
                console.log("카메라가 접속했습니다. 뷰어 준비 신호를 다시 보냅니다.");
                signalingSocket.send(JSON.stringify({ type: "viewer_ready" }));
                
            } else if (message.type === 'offer') {
                console.log("카메라로부터 Offer를 받았습니다. Answer를 생성합니다.");
                if (!peerConnection) initPeerConnection();
                
                await peerConnection.setRemoteDescription(new RTCSessionDescription(message.sdp));
                const answer = await peerConnection.createAnswer();
                await peerConnection.setLocalDescription(answer);
                
                signalingSocket.send(JSON.stringify({
                    type: "answer",
                    sdp: peerConnection.localDescription
                }));
                
            } else if (message.type === 'answer') {
                console.log("카메라로부터 Answer를 받았습니다.");
                await peerConnection.setRemoteDescription(new RTCSessionDescription(message.sdp));
            } else if (message.type === 'candidate') {
                if (peerConnection) {
                    await peerConnection.addIceCandidate(new RTCIceCandidate(message.candidate));
                }
            }
        };

        signalingSocket.onclose = () => {
            console.log("WebSocket disconnected.");
            handleDisconnect();
        };
    }

    async function createOffer() {
        if (!peerConnection) return;
        const offer = await peerConnection.createOffer();
        await peerConnection.setLocalDescription(offer);
        
        signalingSocket.send(JSON.stringify({
            type: "offer",
            sdp: peerConnection.localDescription
        }));
    }

    function handleDisconnect() {
        statusBadge.className = 'status-badge connecting';
        statusBadge.innerHTML = '<i class="fa-solid fa-circle-notch fa-spin"></i> 연결 끊김';
        statusBadge.style.backgroundColor = 'rgba(239, 68, 68, 0.8)';
        
        remoteVideo.style.display = 'none';
        infoMessage.style.display = 'flex';
        controlsArea.style.display = 'none';
        
        loader.style.display = 'none';
        infoText.innerHTML = "CCTV 카메라와의 연결이 끊어졌습니다.";
    }

    // 5. 마이크 버튼 이벤트 (양방향 오디오)
    if (btnMic) {
        btnMic.addEventListener("click", async function() {
            if (!localAudioStream) {
                try {
                    localAudioStream = await navigator.mediaDevices.getUserMedia({ audio: true });
                    const audioTrack = localAudioStream.getAudioTracks()[0];
                    peerConnection.addTrack(audioTrack, localAudioStream);
                    
                    btnMic.innerHTML = '<i class="fa-solid fa-microphone"></i>';
                    btnMic.style.color = '#2ecc71';
                    
                    createOffer();
                } catch (err) {
                    console.error("마이크 접근 오류:", err);
                    alert("마이크를 사용할 수 없거나 권한이 거부되었습니다.");
                }
            } else {
                const audioTrack = localAudioStream.getAudioTracks()[0];
                audioTrack.enabled = !audioTrack.enabled;
                
                if (audioTrack.enabled) {
                    btnMic.innerHTML = '<i class="fa-solid fa-microphone"></i>';
                    btnMic.style.color = '#2ecc71';
                } else {
                    btnMic.innerHTML = '<i class="fa-solid fa-microphone-slash"></i>';
                    btnMic.style.color = '';
                }
            }
        });
    }

    // 6. 종료 버튼 이벤트
    if (btnDisconnect) {
        btnDisconnect.addEventListener("click", function() {
            if (peerConnection) peerConnection.close();
            if (signalingSocket) signalingSocket.close();
            window.location.href = '/';
        });
    }

    // 페이지 시작 시 시그널링 서버 연결
    connectSignalingServer();
});
