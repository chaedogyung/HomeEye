/**
 * HomeEye 메인 홈 화면 스크립트 (index.js)
 *
 * 주요 역할:
 * 1. 서버 세션 및 기기 식별 쿠키 초기화 (/bff/session/init)
 * 2. 등록된 기기의 역할(CAMERA / MONITOR)에 따른 자동 진입 및 모드 선택
 * 3. DOM XSS 방지를 위해 동적 텍스트는 textContent로만 렌더링
 * 4. 현재 기기 로그아웃 및 전체 기기 원격 로그아웃(/bff/auth/logout, /bff/auth/logout-all) 처리
 * 5. 최근 CCTV 접속 이력(/bff/logs/recent) 조회 및 화면 표시
 */
document.addEventListener("DOMContentLoaded", function () {
    const btnCamera = document.getElementById("btnCamera");
    const btnViewer = document.getElementById("btnViewer");
    const loginLink = document.getElementById("loginLink");
    const logoutLink = document.getElementById("logoutLink");
    const logoutAllLink = document.getElementById("logoutAllLink");
    const btnRefreshLogs = document.getElementById("btnRefreshLogs");

    const ROLE_ROUTE = {
        CAMERA:  { url: '/camera', label: '카메라 송출 화면' },
        MONITOR: { url: '/viewer', label: 'CCTV 뷰어 화면' }
    };

    const EVENT_LABEL = {
        CAMERA_ON:      { text: '카메라 송출 시작', color: '#4ade80' },
        CAMERA_OFF:     { text: '카메라 송출 종료', color: '#94a3b8' },
        VIEWER_JOIN:    { text: '뷰어 접속',       color: '#60a5fa' },
        VIEWER_LEAVE:   { text: '뷰어 종료',       color: '#94a3b8' },
        RELAY_FALLBACK: { text: '서버 중계 전환',   color: '#fbbf24' }
    };

    const CONNECTION_MODE_LABEL = {
        SIGNALING:         '실시간 연결',
        SERVER_RELAY:      '서버 중계',
        SERVER_RELAY_E2EE: '암호화 서버 중계',
        WEBRTC:            '직접 연결(P2P)',
        TURN_RELAY:        '외부망 중계(TURN)'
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
            if (logoutAllLink) logoutAllLink.style.display = 'none';
            if (loginLink) loginLink.style.display = 'inline-block';
            return;
        }

        if (loginLink) loginLink.style.display = 'none';
        if (logoutLink) logoutLink.style.display = 'inline-block';
        if (logoutAllLink) logoutAllLink.style.display = 'inline-block';

        myDevice = data.currentDevice || null;
        if (myDevice && ROLE_ROUTE[myDevice.deviceRole]) {
            updateActionButtons(myDevice);
            if (!skipAutoEnter) {
                showAutoEnterBanner(myDevice);
            }
        }

        renderDeviceList(data.devices || []);
        loadRecentAccessLogs();
    }).catch(() => {
        if (logoutLink) logoutLink.style.display = 'none';
        if (logoutAllLink) logoutAllLink.style.display = 'none';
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
            roleRow.style = 'font-size: 0.85rem; color: #ccc; display: flex; align-items: center; gap: 8px; flex-wrap: wrap;';
            const roleSpan = document.createElement('span');
            roleSpan.textContent = `역할: ${roleText}`;
            roleRow.appendChild(roleSpan);

            if (device.deviceRole === 'CAMERA') {
                const statusBadge = document.createElement('span');
                if (device.online) {
                    statusBadge.textContent = '● 실시간 송출 중';
                    statusBadge.style = 'font-size: 0.78rem; font-weight: bold; color: #4ade80; background: rgba(34,197,94,0.18); padding: 2px 8px; border-radius: 999px;';
                } else {
                    statusBadge.textContent = '● 오프라인';
                    statusBadge.style = 'font-size: 0.78rem; color: #94a3b8; background: rgba(148,163,184,0.16); padding: 2px 8px; border-radius: 999px;';
                }
                roleRow.appendChild(statusBadge);
            }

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
                connectBtn.textContent = device.online ? '실시간 보기' : 'CCTV 접속';
                connectBtn.style = device.online
                    ? 'padding: 8px 12px; border: none; border-radius: 5px; background: #22c55e; color: white; cursor: pointer; font-weight: bold;'
                    : 'padding: 8px 12px; border: none; border-radius: 5px; background: #3b82f6; color: white; cursor: pointer; font-weight: bold;';
                connectBtn.onclick = () => openCameraInViewer(device.deviceToken);
                btnGroup.appendChild(connectBtn);
            }

            if (!isCurrent) {
                const remoteLogoutBtn = document.createElement('button');
                remoteLogoutBtn.innerHTML = '<i class="fa-solid fa-right-from-bracket"></i>';
                remoteLogoutBtn.title = '이 기기 원격 로그아웃';
                remoteLogoutBtn.style = 'padding: 8px 10px; border: 1px solid rgba(251,191,36,0.5); border-radius: 5px; background: rgba(251,191,36,0.15); color: #fcd34d; cursor: pointer;';
                remoteLogoutBtn.onclick = () => remoteLogoutDevice(device);
                btnGroup.appendChild(remoteLogoutBtn);
            }

            const renameBtn = document.createElement('button');
            renameBtn.innerHTML = '<i class="fa-solid fa-pen"></i>';
            renameBtn.title = '기기 이름 변경';
            renameBtn.style = 'padding: 8px 10px; border: 1px solid rgba(96,165,250,0.5); border-radius: 5px; background: rgba(59,130,246,0.15); color: #93c5fd; cursor: pointer;';
            renameBtn.onclick = () => renameDevice(device);
            btnGroup.appendChild(renameBtn);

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

    function loadRecentAccessLogs() {
        const section = document.getElementById("accessLogSection");
        const container = document.getElementById("accessLogContainer");
        if (!section || !container || !isAuthenticated) return;

        fetch('/bff/logs/recent', { method: 'POST' })
            .then(res => {
                if (res.status === 401) {
                    window.location.href = '/login';
                    return null;
                }
                return res.ok ? res.json() : null;
            })
            .then(logs => {
                if (!Array.isArray(logs)) return;
                section.style.display = 'block';
                container.innerHTML = '';

                if (logs.length === 0) {
                    const empty = document.createElement('div');
                    empty.style = 'font-size: 0.85rem; color: #94a3b8; text-align: center; padding: 12px 0;';
                    empty.textContent = '아직 기록된 CCTV 송출·접속 이력이 없습니다.';
                    container.appendChild(empty);
                    return;
                }

                logs.forEach(log => {
                    const meta = EVENT_LABEL[log.eventType] || { text: log.eventType || '이벤트', color: '#e2e8f0' };
                    const row = document.createElement('div');
                    row.style = 'padding: 10px 12px; background: rgba(0,0,0,0.22); border-radius: 8px; display: flex; justify-content: space-between; align-items: center; gap: 10px; font-size: 0.85rem;';

                    const left = document.createElement('div');
                    left.style = 'min-width: 0; word-break: break-word;';

                    const badge = document.createElement('span');
                    badge.textContent = meta.text;
                    badge.style = `font-weight: bold; color: ${meta.color}; margin-right: 8px;`;

                    const dev = document.createElement('span');
                    dev.style = 'color: #f8fafc;';
                    dev.textContent = log.deviceName || '기기';

                    const sub = document.createElement('div');
                    sub.style = 'font-size: 0.76rem; color: #94a3b8; margin-top: 3px;';
                    const modeText = log.connectionMode
                        ? (CONNECTION_MODE_LABEL[log.connectionMode] || log.connectionMode)
                        : '';
                    const modePart = modeText ? `[${modeText}]` : '';
                    const ipPart = log.clientIp ? ` IP: ${log.clientIp}` : '';
                    sub.textContent = `${modePart}${ipPart}`.trim();

                    left.appendChild(badge);
                    left.appendChild(dev);
                    if (sub.textContent) {
                        left.appendChild(sub);
                    }

                    const timeEl = document.createElement('div');
                    timeEl.style = 'font-size: 0.75rem; color: #cbd5e1; white-space: nowrap; flex-shrink: 0;';
                    timeEl.textContent = log.createdAt || '';

                    row.appendChild(left);
                    row.appendChild(timeEl);
                    container.appendChild(row);
                });
            }).catch(() => {});
    }

    if (btnRefreshLogs) {
        btnRefreshLogs.addEventListener("click", () => {
            loadRecentAccessLogs();
        });
    }

    // 다른 탭/외부망에서 복귀했을 때 같은 계정의 카메라 온라인 상태와 접속 이력을 최신화
    document.addEventListener('visibilitychange', function () {
        if (document.visibilityState !== 'visible' || !isAuthenticated) return;
        fetch('/bff/devices/list', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({})
        }).then(res => res.ok ? res.json() : null)
            .then(devices => {
                if (Array.isArray(devices)) {
                    renderDeviceList(devices);
                }
            }).catch(() => {});
        loadRecentAccessLogs();
    });

    // URL에 cameraId를 노출하지 않고 서버 세션에 암호화 토큰 전달 후 /viewer 로 이동
    async function openCameraInViewer(deviceToken) {
        if (!myDevice || myDevice.deviceRole !== 'MONITOR') {
            alert("보안 정책상 뷰어(MONITOR)로 등록된 기기에서만 CCTV 화면을 시청할 수 있습니다.\n먼저 이 기기를 뷰어로 등록해 주세요.");
            registerDevice("MONITOR", "/viewer");
            return;
        }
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

    function renameDevice(device) {
        const nextName = prompt(`'${device.deviceName}'의 새 이름을 입력하세요 (1~60자)`, device.deviceName);
        if (!nextName || !nextName.trim()) return;
        const trimmed = nextName.trim();
        if (trimmed.length > 60) {
            alert("기기 이름은 최대 60자까지 입력할 수 있습니다.");
            return;
        }
        fetch('/bff/devices/rename', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ deviceToken: device.deviceToken, deviceName: trimmed })
        }).then(async res => {
            if (res.status === 401) {
                window.location.href = '/login';
                return;
            }
            if (res.ok) {
                window.location.reload();
            } else {
                const data = await res.json().catch(() => ({}));
                alert(data.message || "기기 이름 변경에 실패했습니다.");
            }
        }).catch(() => alert("서버 연결 실패"));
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

    function remoteLogoutDevice(device) {
        if (!confirm(`'${device.deviceName}' 기기를 원격 로그아웃하고 실시간 연결을 끊으시겠습니까?`)) return;

        fetch('/bff/auth/logout-device', {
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
                alert(`'${device.deviceName}' 기기가 원격 로그아웃되었습니다.`);
                window.location.reload();
            } else {
                const msg = await res.text();
                alert(msg || "원격 로그아웃에 실패했습니다.");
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

    if (logoutAllLink) {
        logoutAllLink.addEventListener("click", function (e) {
            e.preventDefault();
            if (!confirm("현재 기기를 포함해 이 계정으로 로그인된 모든 기기에서 원격 로그아웃하시겠습니까?")) return;
            fetch('/bff/auth/logout-all', { method: 'POST' })
                .finally(() => {
                    localStorage.removeItem("jwtToken");
                    localStorage.removeItem("deviceId");
                    alert("모든 기기에서 원격 로그아웃되었습니다.");
                    window.location.href = '/login';
                });
        });
    }

    // 공지·고객센터 모달 & 비밀번호 변경 모달
    const openSupportLink = document.getElementById("openSupportLink");
    const supportModal = document.getElementById("supportModal");
    const closeSupportModal = document.getElementById("closeSupportModal");
    const tabNotices = document.getElementById("tabNotices");
    const tabInquiry = document.getElementById("tabInquiry");
    const supportNoticesPane = document.getElementById("supportNoticesPane");
    const supportInquiryPane = document.getElementById("supportInquiryPane");
    const userTicketForm = document.getElementById("userTicketForm");
    const openChangePwLink = document.getElementById("openChangePwLink");
    const changePwModal = document.getElementById("changePwModal");
    const closeChangePwModal = document.getElementById("closeChangePwModal");
    const changePwForm = document.getElementById("changePwForm");

    // 로그인 상태일 때 비밀번호 변경 링크 표시 (세션 초기화 완료 후 확인)
    setTimeout(() => {
        if (isAuthenticated && openChangePwLink) {
            openChangePwLink.style.display = 'inline';
        }
    }, 600);

    function loadSupportNotices() {
        if (!supportNoticesPane) return;
        supportNoticesPane.textContent = '불러오는 중...';
        fetch('/bff/support/notices')
            .then(res => res.ok ? res.json() : [])
            .then(list => {
                supportNoticesPane.replaceChildren();
                if (!Array.isArray(list) || list.length === 0) {
                    const p = document.createElement('div');
                    p.style = 'color:#94a3b8; font-size:0.85rem; text-align:center; padding:18px 0;';
                    p.textContent = '등록된 공지사항·FAQ가 없습니다.';
                    supportNoticesPane.appendChild(p);
                    return;
                }
                list.forEach(n => {
                    const card = document.createElement('div');
                    card.style = 'background:rgba(15,23,42,0.7); border:1px solid #334155; border-radius:10px; padding:12px; margin-bottom:10px;';
                    const title = document.createElement('div');
                    title.style = 'font-weight:bold; font-size:0.92rem; color:#f8fafc; margin-bottom:6px;';
                    title.textContent = `${n.pinned ? '[고정] ' : ''}[${n.category}] ${n.title}`;
                    const content = document.createElement('div');
                    content.style = 'font-size:0.83rem; color:#cbd5e1; white-space:pre-wrap; line-height:1.45;';
                    content.textContent = n.content || '';
                    card.append(title, content);
                    supportNoticesPane.appendChild(card);
                });
            }).catch(() => {
                supportNoticesPane.textContent = '공지사항을 불러오지 못했습니다.';
            });
    }

    function loadMyTickets() {
        const box = document.getElementById("myTicketsList");
        if (!box) return;
        if (!isAuthenticated) {
            box.textContent = '로그인 후 문의 접수 및 답변 확인이 가능합니다.';
            return;
        }
        fetch('/bff/support/tickets/my')
            .then(res => res.ok ? res.json() : [])
            .then(list => {
                box.replaceChildren();
                if (!Array.isArray(list) || list.length === 0) {
                    const empty = document.createElement('div');
                    empty.style = 'color:#94a3b8; font-size:0.82rem;';
                    empty.textContent = '접수한 문의가 없습니다.';
                    box.appendChild(empty);
                    return;
                }
                list.forEach(t => {
                    const card = document.createElement('div');
                    card.style = 'background:rgba(15,23,42,0.7); border:1px solid #334155; border-radius:8px; padding:10px; margin-bottom:8px; font-size:0.82rem;';
                    const head = document.createElement('div');
                    head.style = 'font-weight:bold; color:#f8fafc; margin-bottom:4px;';
                    head.textContent = `[${t.status}] ${t.title}`;
                    const body = document.createElement('div');
                    body.style = 'color:#cbd5e1; white-space:pre-wrap;';
                    body.textContent = t.content || '';
                    card.append(head, body);
                    if (t.adminReply) {
                        const rep = document.createElement('div');
                        rep.style = 'margin-top:6px; padding:8px; background:rgba(37,99,235,0.2); border-radius:6px; color:#bfdbfe; white-space:pre-wrap;';
                        rep.textContent = '관리자 답변: ' + t.adminReply;
                        card.appendChild(rep);
                    }
                    box.appendChild(card);
                });
            }).catch(() => {});
    }

    if (openSupportLink && supportModal) {
        openSupportLink.addEventListener("click", (e) => {
            e.preventDefault();
            supportModal.style.display = 'flex';
            loadSupportNotices();
        });
        closeSupportModal?.addEventListener("click", () => { supportModal.style.display = 'none'; });
        tabNotices?.addEventListener("click", () => {
            tabNotices.style.background = '#2563eb'; tabNotices.style.color = '#fff';
            tabInquiry.style.background = '#334155'; tabInquiry.style.color = '#cbd5e1';
            supportNoticesPane.style.display = 'block';
            supportInquiryPane.style.display = 'none';
            loadSupportNotices();
        });
        tabInquiry?.addEventListener("click", () => {
            tabInquiry.style.background = '#2563eb'; tabInquiry.style.color = '#fff';
            tabNotices.style.background = '#334155'; tabNotices.style.color = '#cbd5e1';
            supportNoticesPane.style.display = 'none';
            supportInquiryPane.style.display = 'block';
            loadMyTickets();
        });
    }

    if (userTicketForm) {
        userTicketForm.addEventListener("submit", async (e) => {
            e.preventDefault();
            if (!isAuthenticated) {
                alert("로그인이 필요합니다.");
                window.location.href = '/login';
                return;
            }
            const title = document.getElementById("userTicketTitle").value.trim();
            const content = document.getElementById("userTicketContent").value.trim();
            if (title.length < 2 || title.length > 200) {
                alert("제목은 2자 이상 200자 이하로 입력해 주세요.");
                return;
            }
            if (content.length < 5 || content.length > 5000) {
                alert("상세 내용은 5자 이상 5,000자 이하로 입력해 주세요.");
                return;
            }
            const res = await fetch('/bff/support/tickets', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({
                    category: document.getElementById("userTicketCategory").value,
                    title,
                    content,
                    deviceInfo: navigator.userAgent.slice(0, 120)
                })
            });
            const data = await res.json().catch(() => ({}));
            if (res.ok) {
                alert("문의/민원이 정상 접수되었습니다.");
                userTicketForm.reset();
                loadMyTickets();
            } else {
                alert(data.message || "접수에 실패했습니다.");
            }
        });
    }

    if (openChangePwLink && changePwModal) {
        openChangePwLink.addEventListener("click", (e) => {
            e.preventDefault();
            changePwForm?.reset();
            changePwModal.style.display = 'flex';
        });
        closeChangePwModal?.addEventListener("click", () => { changePwModal.style.display = 'none'; });
    }

    if (changePwForm) {
        changePwForm.addEventListener("submit", async (e) => {
            e.preventDefault();
            const currentPassword = document.getElementById("curPasswordInput").value;
            const newPassword = document.getElementById("newPasswordInput").value;
            const confirmPassword = document.getElementById("confirmPasswordInput").value;
            if (newPassword !== confirmPassword) {
                alert("새 비밀번호와 확인 비밀번호가 일치하지 않습니다.");
                return;
            }
            const res = await fetch('/bff/auth/change-password', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ currentPassword, newPassword })
            });
            const data = await res.json().catch(() => ({}));
            if (res.ok) {
                alert(data.message || "비밀번호가 변경되었습니다. 다시 로그인해 주세요.");
                window.location.href = '/login';
            } else {
                alert(data.message || "비밀번호 변경에 실패했습니다.");
            }
        });
    }
});

