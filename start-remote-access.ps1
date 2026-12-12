<#
.SYNOPSIS
    HomeEye 외부망(LTE/5G/타 Wi-Fi) HTTPS 접속 터널을 실행합니다.
.DESCRIPTION
    집 PC에서 실행 중인 HomeEye(localhost:8080)에 무료 Cloudflare Quick Tunnel(HTTPS)을 연결하여,
    서로 다른 네트워크(집 Wi-Fi <-> 외부 5G/LTE)에 있는 스마트폰들이
    같은 아이디로 로그인해 실시간 CCTV를 송출/시청할 수 있게 합니다.
#>

$ErrorActionPreference = "Stop"

Write-Host "=== HomeEye 외부망(HTTPS) 접속 준비 ===" -ForegroundColor Cyan

# 1. 로컬 서버 구동 상태 확인
$p8080 = Get-NetTCPConnection -State Listen -LocalPort 8080 -ErrorAction SilentlyContinue
$p8081 = Get-NetTCPConnection -State Listen -LocalPort 8081 -ErrorAction SilentlyContinue

if (-not $p8081) {
    Write-Warning "HomeEyeData (포트 8081)가 실행 중이 아닙니다. 먼저 HomeEyeDataApplication을 실행해 주세요."
}
if (-not $p8080) {
    Write-Warning "HomeEye (포트 8080)가 실행 중이 아닙니다. 먼저 HomeEyeApplication을 실행해 주세요."
}

# 2. cloudflared 실행 파일 확인 (PATH -> 로컬 .tools 폴더 -> 자동 다운로드)
$cloudflaredCmd = Get-Command cloudflared -ErrorAction SilentlyContinue
$cloudflaredPath = if ($cloudflaredCmd) { $cloudflaredCmd.Source } else { Join-Path $PSScriptRoot ".tools\cloudflared.exe" }

if (-not (Test-Path $cloudflaredPath)) {
    Write-Host "cloudflared가 없어 공식 Windows 바이너리를 다운로드합니다..." -ForegroundColor Yellow
    $toolsDir = Split-Path $cloudflaredPath -Parent
    New-Item -ItemType Directory -Force -Path $toolsDir | Out-Null
    $downloadUrl = "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe"
    Invoke-WebRequest -Uri $downloadUrl -OutFile $cloudflaredPath -UseBasicParsing
    Write-Host "다운로드 완료: $cloudflaredPath" -ForegroundColor Green
}

Write-Host ""
Write-Host "아래 출력되는 https://*.trycloudflare.com 주소를" -ForegroundColor Green
Write-Host "집 안 카메라 폰(Wi-Fi)과 외부 뷰어 폰(LTE/5G)에 각각 입력하고 [같은 아이디]로 로그인하세요." -ForegroundColor Green
Write-Host "종료하려면 Ctrl+C 를 누르세요." -ForegroundColor DarkGray
Write-Host ""

& $cloudflaredPath tunnel --url http://localhost:8080
