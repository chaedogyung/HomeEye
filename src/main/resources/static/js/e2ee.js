/**
 * HomeEye 종단간 암호화(E2EE) 모듈 (e2ee.js)
 *
 * - Web Crypto API 기반 임시 ECDH(P-256) 키 교환 + HKDF-SHA256 + AES-256-GCM 인증 암호화
 * - 개인키와 대칭키는 extractable=false 로 생성되어 JS 메모리에서도 추출 불가
 * - 중계 프레임(relay_frame_e2ee)을 브라우저에서 직접 암호화/복호화하므로
 *   중간 프록시(Cloudflare) 및 HomeEye 서버조차 영상 내용을 열람할 수 없음
 * - 단조 증가 시퀀스 번호(seq) + GCM AAD 바인딩으로 프레임 재전송(Replay)·변조 차단
 * - 양쪽 기기 화면에 동일한 6자리 보안 확인 코드(SAS)를 표시해 중간자 공격(MITM) 탐지 지원
 */
(function (global) {
    'use strict';

    const HKDF_SALT = new TextEncoder().encode('HomeEye-E2EE-Salt-2026-v1');
    const HKDF_KEY_INFO = new TextEncoder().encode('HomeEye-E2EE-AES256GCM-Key-v1');
    const HKDF_SAS_INFO = new TextEncoder().encode('HomeEye-E2EE-SAS-Code-v1');

    function isSupported() {
        return Boolean(global.crypto && global.crypto.subtle && typeof global.crypto.getRandomValues === 'function');
    }

    function arrayBufferToBase64(buffer) {
        const bytes = new Uint8Array(buffer);
        const chunkSize = 0x8000;
        let binary = '';
        for (let i = 0; i < bytes.length; i += chunkSize) {
            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunkSize));
        }
        return btoa(binary);
    }

    function base64ToUint8Array(b64) {
        const binary = atob(b64);
        const len = binary.length;
        const bytes = new Uint8Array(len);
        for (let i = 0; i < len; i++) {
            bytes[i] = binary.charCodeAt(i);
        }
        return bytes;
    }

    function encodeSeqAad(seq) {
        return new TextEncoder().encode('HE-FRAME-SEQ:' + String(seq));
    }

    async function createSession() {
        if (!isSupported()) {
            throw new Error('Web Crypto API is not available (HTTPS or localhost required)');
        }
        const keyPair = await global.crypto.subtle.generateKey(
            { name: 'ECDH', namedCurve: 'P-256' },
            false,
            ['deriveBits']
        );
        const rawJwk = await global.crypto.subtle.exportKey('jwk', keyPair.publicKey);
        const publicJwk = {
            kty: rawJwk.kty,
            crv: rawJwk.crv,
            x: rawJwk.x,
            y: rawJwk.y
        };
        return {
            privateKey: keyPair.privateKey,
            publicJwk: publicJwk
        };
    }

    async function derivePeerContext(mySession, remoteJwk) {
        if (!mySession || !mySession.privateKey || !remoteJwk) {
            throw new Error('Invalid E2EE key exchange parameters');
        }
        if (remoteJwk.kty !== 'EC' || remoteJwk.crv !== 'P-256' || !remoteJwk.x || !remoteJwk.y) {
            throw new Error('Invalid remote ECDH public key');
        }

        const remotePublicKey = await global.crypto.subtle.importKey(
            'jwk',
            {
                kty: 'EC',
                crv: 'P-256',
                x: remoteJwk.x,
                y: remoteJwk.y
            },
            { name: 'ECDH', namedCurve: 'P-256' },
            false,
            []
        );

        const sharedBits = await global.crypto.subtle.deriveBits(
            { name: 'ECDH', public: remotePublicKey },
            mySession.privateKey,
            256
        );

        const hkdfBaseKey = await global.crypto.subtle.importKey(
            'raw',
            sharedBits,
            { name: 'HKDF' },
            false,
            ['deriveKey', 'deriveBits']
        );

        const aesKey = await global.crypto.subtle.deriveKey(
            {
                name: 'HKDF',
                hash: 'SHA-256',
                salt: HKDF_SALT,
                info: HKDF_KEY_INFO
            },
            hkdfBaseKey,
            { name: 'AES-GCM', length: 256 },
            false,
            ['encrypt', 'decrypt']
        );

        const sasBits = await global.crypto.subtle.deriveBits(
            {
                name: 'HKDF',
                hash: 'SHA-256',
                salt: HKDF_SALT,
                info: HKDF_SAS_INFO
            },
            hkdfBaseKey,
            32
        );
        const sasView = new DataView(sasBits);
        const sasNum = sasView.getUint32(0, false) % 1000000;
        const sasStr = String(sasNum).padStart(6, '0');
        const sasCode = sasStr.slice(0, 3) + '-' + sasStr.slice(3);

        return {
            aesKey: aesKey,
            sasCode: sasCode,
            sendSeq: 0,
            lastRecvSeq: 0
        };
    }

    async function encryptFrame(peerCtx, plainArrayBuffer) {
        if (!peerCtx || !peerCtx.aesKey) {
            throw new Error('E2EE session not established');
        }
        peerCtx.sendSeq += 1;
        const seq = peerCtx.sendSeq;
        const iv = new Uint8Array(12);
        global.crypto.getRandomValues(iv);

        const cipherBuffer = await global.crypto.subtle.encrypt(
            {
                name: 'AES-GCM',
                iv: iv,
                additionalData: encodeSeqAad(seq),
                tagLength: 128
            },
            peerCtx.aesKey,
            plainArrayBuffer
        );

        return {
            iv: arrayBufferToBase64(iv.buffer),
            seq: seq,
            ct: arrayBufferToBase64(cipherBuffer)
        };
    }

    async function decryptFrame(peerCtx, ivB64, seq, ctB64) {
        if (!peerCtx || !peerCtx.aesKey) {
            return null;
        }
        if (typeof seq !== 'number' || !Number.isFinite(seq) || seq <= peerCtx.lastRecvSeq) {
            return null; // 재전송(Replay) 또는 역순 변조 프레임 차단
        }
        if (typeof ivB64 !== 'string' || typeof ctB64 !== 'string') {
            return null;
        }
        try {
            const iv = base64ToUint8Array(ivB64);
            if (iv.length !== 12) return null;
            const ct = base64ToUint8Array(ctB64);
            const plainBuffer = await global.crypto.subtle.decrypt(
                {
                    name: 'AES-GCM',
                    iv: iv,
                    additionalData: encodeSeqAad(seq),
                    tagLength: 128
                },
                peerCtx.aesKey,
                ct
            );
            peerCtx.lastRecvSeq = seq;
            return plainBuffer;
        } catch (_) {
            return null; // 복호화 또는 인증 태그 검증 실패
        }
    }

    /**
     * 비디오/중계 이미지 요소에서 우클릭 저장, 드래그, PiP, 원격 캐스팅 등 유출 경로를 차단합니다.
     */
    function protectMediaElement(el) {
        if (!el) return;
        el.addEventListener('contextmenu', function (e) {
            e.preventDefault();
        });
        el.addEventListener('dragstart', function (e) {
            e.preventDefault();
        });
        el.draggable = false;
        el.style.userSelect = 'none';
        el.style.webkitUserSelect = 'none';
        el.style.webkitTouchCallout = 'none';
        if (el.tagName === 'VIDEO') {
            el.disablePictureInPicture = true;
            el.disableRemotePlayback = true;
            el.setAttribute('controlsList', 'nodownload noplaybackrate');
        }
    }

    global.HomeEyeE2EE = {
        isSupported: isSupported,
        createSession: createSession,
        derivePeerContext: derivePeerContext,
        encryptFrame: encryptFrame,
        decryptFrame: decryptFrame,
        protectMediaElement: protectMediaElement
    };
})(window);
