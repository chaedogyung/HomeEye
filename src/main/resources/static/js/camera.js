document.addEventListener("DOMContentLoaded", function () {
    // 이 화면을 벗어나 메인으로 돌아갔을 때 자동 진입이 다시 일어나지 않도록 표시
    sessionStorage.setItem("skipAutoEnter", "1");

    // 1. HTML 요소 가져오기
    const videoElement = document.getElementById("cameraFeed");
    const errorMessage = document.getElementById("errorMessage");
    const errorTitle = document.getElementById("errorTitle");
    const errorDetail = document.getElementById("errorDetail");
    const statusBadge = document.getElementById("statusBadge");
    const btnSwitchCamera = document.getElementById("btnSwitchCamera");
    const btnStopCamera = document.getElementById("btnStopCamera");
    const btnRetryCamera = document.getElementById("btnRetryCamera");
    const btnScreenShare = document.getElementById("btnScreenShare");
    const btnTestStream = document.getElementById("btnTestStream");

    let deviceName = "카메라";
    let currentStream = null;
    let testStreamTimer = null;
    let useFrontCamera = true;

    // WebRTC & WebSocket 관련 변수 (암호화된 peerToken별 1:1 관리)
    let signalingSocket = null;
    let iceServersConfig = {
        iceServers: [{ urls: 'stun:stun.l.google.com:19302' }]
    };
    const peerConnections = new Map(); // viewerPeerToken -> RTCPeerConnection
    const pendingCandidates = new Map(); // viewerPeerToken -> RTCIceCandidateInit[]
    const remoteAudios = new Map(); // viewerPeerToken -> HTMLAudioElement

    // 인증된 서버 세션에서 WebRTC 설정 및 기기 이름 로드
    async function loadSessionConfig() {
        const res = await fetch('/bff/webrtc/config', { method: 'POST' });
        if (res.status === 401) {
            alert("로그인이 필요합니다.");
            window.location.href = '/login';
            return false;
        }
        if (res.ok) {
            const data = await res.json();
            if (Array.isArray(data.iceServers) && data.iceServers.length > 0) {
                iceServersConfig = { iceServers: data.iceServers };
            }
            if (data.deviceName) {
                deviceName = data.deviceName;
            }
        }
        return true;
    }

    function sendSignal(payload) {
        if (signalingSocket && signalingSocket.readyState === WebSocket.OPEN) {
            signalingSocket.send(JSON.stringify(payload));
        }
    }

    // 2. 시그널링 서버(WebSocket) 연결 (계정/기기 ID는 서버 세션·HttpOnly 쿠키로 자동 인증)
    function connectSignalingServer() {
        const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
        signalingSocket = new WebSocket(protocol + '//' + window.location.host + '/signaling?role=CAMERA');

        signalingSocket.onmessage = async (event) => {
            const message = JSON.parse(event.data);
            const viewerToken = message.fromPeerToken;
            if (!viewerToken) return;

            if (message.type === 'viewer_ready') {
                await createOfferForViewer(viewerToken);
            } else if (message.type === 'offer') {
                const pc = peerConnections.get(viewerToken) || createPeerConnection(viewerToken);
                await pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                await flushPendingCandidates(viewerToken, pc);
                const answer = await pc.createAnswer();
                await pc.setLocalDescription(answer);

                sendSignal({
                    type: "answer",
                    targetPeerToken: viewerToken,
                    sdp: pc.localDescription
                });
            } else if (message.type === 'answer') {
                const pc = peerConnections.get(viewerToken);
                if (pc) {
                    await pc.setRemoteDescription(new RTCSessionDescription(message.sdp));
                    await flushPendingCandidates(viewerToken, pc);
                }
            } else if (message.type === 'candidate') {
                const pc = peerConnections.get(viewerToken);
                if (pc && pc.remoteDescription) {
                    try {
                        await pc.addIceCandidate(new RTCIceCandidate(message.candidate));
                    } catch (_) {
                    }
                } else {
                    const queue = pendingCandidates.get(viewerToken) || [];
                    queue.push(message.candidate);
                    pendingCandidates.set(viewerToken, queue);
                }
            } else if (message.type === 'viewer_disconnected') {
                closePeerConnection(viewerToken);
            }
        };

        signalingSocket.onclose = () => {
            statusBadge.style.display = 'none';
        };
    }

    async function flushPendingCandidates(viewerToken, pc) {
        const queue = pendingCandidates.get(viewerToken);
        if (!queue || queue.length === 0) return;
        pendingCandidates.delete(viewerToken);
        for (const candidate of queue) {
            try {
                await pc.addIceCandidate(new RTCIceCandidate(candidate));
            } catch (_) {
            }
        }
    }

    // 3. 특정 뷰어용 WebRTC PeerConnection 생성
    function createPeerConnection(viewerToken) {
        closePeerConnection(viewerToken);

        const pc = new RTCPeerConnection(iceServersConfig);
        peerConnections.set(viewerToken, pc);

        pc.onicecandidate = (event) => {
            if (event.candidate) {
                sendSignal({
                    type: "candidate",
                    targetPeerToken: viewerToken,
                    candidate: event.candidate
                });
            }
        };

        // 뷰어로부터 수신된 오디오 트랙 처리 (DOM id에 식별자 노출 없이 Map으로 관리)
        pc.ontrack = (event) => {
            let remoteAudio = remoteAudios.get(viewerToken);
            if (!remoteAudio) {
                remoteAudio = document.createElement("audio");
                remoteAudio.autoplay = true;
                document.body.appendChild(remoteAudio);
                remoteAudios.set(viewerToken, remoteAudio);
            }
            if (remoteAudio.srcObject !== event.streams[0]) {
                remoteAudio.srcObject = event.streams[0];
            }
        };

        pc.onconnectionstatechange = () => {
            if (pc.connectionState === 'failed' || pc.connectionState === 'closed') {
                closePeerConnection(viewerToken);
            }
        };

        if (currentStream) {
            currentStream.getTracks().forEach(track => {
                pc.addTrack(track, currentStream);
            });
        }

        return pc;
    }

    function closePeerConnection(viewerToken) {
        const pc = peerConnections.get(viewerToken);
        if (pc) {
            pc.close();
            peerConnections.delete(viewerToken);
        }
        pendingCandidates.delete(viewerToken);
        const remoteAudio = remoteAudios.get(viewerToken);
        if (remoteAudio) {
            remoteAudio.srcObject = null;
            remoteAudio.remove();
            remoteAudios.delete(viewerToken);
        }
    }

    function closeAllPeerConnections() {
        for (const viewerToken of Array.from(peerConnections.keys())) {
            closePeerConnection(viewerToken);
        }
    }

    // 4. 특정 뷰어에게 Offer 생성 및 전송
    async function createOfferForViewer(viewerToken) {
        if (!currentStream) return;
        const pc = createPeerConnection(viewerToken);
        const offer = await pc.createOffer();
        await pc.setLocalDescription(offer);

        sendSignal({
            type: "offer",
            targetPeerToken: viewerToken,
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

    function stopTestStreamLoop() {
        if (testStreamTimer) {
            clearInterval(testStreamTimer);
            testStreamTimer = null;
        }
    }

    // 확보한 스트림(실제 카메라 / 화면 공유 / 테스트 영상)을 화면 및 WebRTC에 적용
    function applyStream(newStream, badgeLabel) {
        const prevStream = currentStream;
        currentStream = newStream;
        videoElement.srcObject = currentStream;

        errorMessage.style.display = 'none';
        videoElement.style.display = 'block';
        statusBadge.style.display = 'flex';
        statusBadge.innerHTML = `<i class="fa-solid fa-circle" style="color:red;"></i> ${badgeLabel}`;

        if (peerConnections.size > 0) {
            replaceTracksForAllPeers(currentStream);
        }

        if (prevStream) {
            prevStream.getTracks().forEach(track => track.stop());
        }

        if (!signalingSocket || signalingSocket.readyState !== WebSocket.OPEN) {
            connectSignalingServer();
        }
    }

    function showCameraError(title, detail) {
        videoElement.style.display = 'none';
        statusBadge.style.display = 'none';
        if (errorTitle) errorTitle.textContent = title;
        if (errorDetail) errorDetail.textContent = detail;
        if (btnScreenShare) {
            const canScreenShare = !!(navigator.mediaDevices && navigator.mediaDevices.getDisplayMedia);
            btnScreenShare.style.display = canScreenShare ? 'flex' : 'none';
        }
        errorMessage.style.display = 'flex';
    }

    function describeCameraError(err) {
        const name = err && err.name ? err.name : 'UnknownError';
        if (name === 'NotAllowedError' || name === 'PermissionDeniedError' || name === 'SecurityError') {
            return {
                title: '카메라 권한이 차단되었습니다',
                detail: '브라우저 주소창 왼쪽 설정에서 카메라를 [허용]으로 변경하거나,\nWindows [설정 > 개인 정보 및 보안 > 카메라] 권한을 확인해 주세요.\n(사내 PC 등에서 웹캠이 막혀 있다면 아래 대체 송출을 사용하세요.)'
            };
        }
        if (name === 'NotFoundError' || name === 'DevicesNotFoundError') {
            return {
                title: '연결된 카메라를 찾을 수 없습니다',
                detail: '이 기기에 사용 가능한 웹캠이 연결되어 있지 않습니다.\n아래 [PC 화면 공유] 또는 [테스트 가상 영상]으로 송출할 수 있습니다.'
            };
        }
        if (name === 'NotReadableError' || name === 'TrackStartError') {
            return {
                title: '카메라가 다른 프로그램에서 사용 중입니다',
                detail: 'Zoom, Teams 또는 다른 브라우저 탭에서 카메라를 점유 중인지 확인 후 다시 시도해 주세요.'
            };
        }
        return {
            title: '카메라를 켤 수 없습니다',
            detail: `오류 코드: ${name}\n카메라 권한 및 연결 상태를 확인하거나 아래 대체 송출 방식을 사용해 주세요.`
        };
    }

    // 6. 카메라 스트림 시작 함수 (마이크 없는 PC를 위해 audio: false 폴백까지 순차 시도)
    async function startCamera() {
        stopTestStreamLoop();

        if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
            showCameraError(
                '보안 환경(HTTPS / localhost)이 필요합니다',
                'HTTP IP 주소에서는 브라우저 보안 정책상 카메라 접근이 차단됩니다.\nPC는 localhost로 접속하거나 HTTPS를 사용해 주세요.\n(테스트가 필요하다면 아래 [테스트 가상 영상 송출]을 사용할 수 있습니다.)'
            );
            return;
        }

        const attempts = [
            {
                label: '송출 중',
                constraints: {
                    video: {
                        facingMode: useFrontCamera ? "user" : "environment",
                        width: { ideal: 1280 },
                        height: { ideal: 720 }
                    },
                    audio: true
                }
            },
            {
                label: '송출 중',
                constraints: { video: true, audio: true }
            },
            {
                label: '송출 중 (무음)',
                constraints: {
                    video: {
                        facingMode: useFrontCamera ? "user" : "environment",
                        width: { ideal: 1280 },
                        height: { ideal: 720 }
                    },
                    audio: false
                }
            },
            {
                label: '송출 중 (무음)',
                constraints: { video: true, audio: false }
            }
        ];

        let newStream = null;
        let badgeLabel = '송출 중';
        let lastError = null;

        for (const attempt of attempts) {
            try {
                newStream = await navigator.mediaDevices.getUserMedia(attempt.constraints);
                badgeLabel = attempt.label;
                break;
            } catch (err) {
                lastError = err;
                console.warn("카메라 요청 실패, 다음 폴백 시도:", attempt.constraints, err.name);
            }
        }

        if (!newStream) {
            console.error("모든 카메라 접근 시도 실패:", lastError);
            const info = describeCameraError(lastError);
            showCameraError(info.title, info.detail);
            return;
        }

        applyStream(newStream, badgeLabel);
        console.log("카메라 스트리밍 시작됨:", badgeLabel);
    }

    // 대체 송출 1: PC 화면 공유 스트림
    async function startScreenShare() {
        if (!navigator.mediaDevices || !navigator.mediaDevices.getDisplayMedia) {
            alert("현재 브라우저 환경에서는 화면 공유를 지원하지 않습니다.");
            return;
        }
        stopTestStreamLoop();
        try {
            const screenStream = await navigator.mediaDevices.getDisplayMedia({
                video: true,
                audio: false
            });
            const videoTrack = screenStream.getVideoTracks()[0];
            if (videoTrack) {
                videoTrack.onended = () => {
                    showCameraError(
                        '화면 공유가 종료되었습니다',
                        '다시 송출하려면 아래 버튼을 선택해 주세요.'
                    );
                };
            }
            applyStream(screenStream, '화면 공유 송출 중');
        } catch (err) {
            console.error("화면 공유 실패:", err);
            if (err && err.name !== 'AbortError' && err.name !== 'NotAllowedError') {
                alert("화면 공유를 시작할 수 없습니다: " + err.name);
            }
        }
    }

    // 대체 송출 2: 카메라/마이크 권한 없이 동작하는 가상 테스트 CCTV 영상 (Canvas captureStream)
    function startTestCanvasStream() {
        stopTestStreamLoop();

        const canvas = document.createElement('canvas');
        canvas.width = 640;
        canvas.height = 360;
        const ctx = canvas.getContext('2d');

        if (!ctx || typeof canvas.captureStream !== 'function') {
            alert("현재 브라우저에서는 가상 테스트 영상 송출을 지원하지 않습니다.");
            return;
        }

        let tick = 0;
        const drawFrame = () => {
            tick++;
            // 배경
            ctx.fillStyle = '#0f172a';
            ctx.fillRect(0, 0, canvas.width, canvas.height);

            // 그리드 선
            ctx.strokeStyle = 'rgba(148, 163, 184, 0.12)';
            ctx.lineWidth = 1;
            for (let x = 0; x < canvas.width; x += 40) {
                ctx.beginPath();
                ctx.moveTo(x, 0);
                ctx.lineTo(x, canvas.height);
                ctx.stroke();
            }
            for (let y = 0; y < canvas.height; y += 40) {
                ctx.beginPath();
                ctx.moveTo(0, y);
                ctx.lineTo(canvas.width, y);
                ctx.stroke();
            }

            // 움직이는 테스트 바 (실시간 송출 확인용)
            const barX = (tick * 6) % (canvas.width + 80) - 80;
            ctx.fillStyle = 'rgba(59, 130, 246, 0.35)';
            ctx.fillRect(barX, 0, 80, canvas.height);

            // 상단 REC 표시
            ctx.fillStyle = (Math.floor(tick / 8) % 2 === 0) ? '#ef4444' : '#7f1d1d';
            ctx.beginPath();
            ctx.arc(32, 32, 8, 0, Math.PI * 2);
            ctx.fill();

            ctx.fillStyle = '#ffffff';
            ctx.font = 'bold 18px sans-serif';
            ctx.fillText('TEST CAM  |  ' + deviceName, 50, 38);

            // 중앙 실시간 시각
            const now = new Date();
            const timeStr = now.toLocaleTimeString('ko-KR', { hour12: false }) + '.' + String(now.getMilliseconds()).padStart(3, '0');
            ctx.fillStyle = '#38bdf8';
            ctx.font = 'bold 44px monospace';
            ctx.textAlign = 'center';
            ctx.fillText(timeStr, canvas.width / 2, canvas.height / 2 + 10);

            ctx.fillStyle = '#94a3b8';
            ctx.font = '15px sans-serif';
            ctx.fillText('가상 테스트 영상 송출 중 (PC 카메라 권한 대체)', canvas.width / 2, canvas.height / 2 + 48);
            ctx.textAlign = 'left';
        };

        drawFrame();
        testStreamTimer = setInterval(drawFrame, 100);

        const canvasStream = canvas.captureStream(15);
        applyStream(canvasStream, '테스트 영상 송출 중');
    }

    // 대체 송출 및 재시도 버튼 이벤트
    if (btnRetryCamera) {
        btnRetryCamera.addEventListener("click", () => startCamera());
    }
    if (btnScreenShare) {
        btnScreenShare.addEventListener("click", () => startScreenShare());
    }
    if (btnTestStream) {
        btnTestStream.addEventListener("click", () => startTestCanvasStream());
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
            stopTestStreamLoop();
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
        stopTestStreamLoop();
        if (currentStream) {
            currentStream.getTracks().forEach(track => track.stop());
        }
        closeAllPeerConnections();
        if (signalingSocket) signalingSocket.close();
    });

    // 서버 세션에서 WebRTC 설정 및 기기 이름 로드 후 카메라 시작
    loadSessionConfig()
        .then((ok) => {
            if (ok) startCamera();
        })
        .catch(() => {
            startCamera();
        });
});


