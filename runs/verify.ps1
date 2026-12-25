# Audit harness: replays the unauth/CORS/input-validation probes against 127.0.0.1:18080.
# Raw responses are saved under runs/http/*.txt for evidence. No business source is modified.
$ErrorActionPreference = 'Continue'
$base = 'http://127.0.0.1:18080'
$outDir = Join-Path $PSScriptRoot 'http'
New-Item -ItemType Directory -Force $outDir | Out-Null

function Req([string]$name, [string[]]$curlArgs) {
    $path = Join-Path $outDir ($name + '.txt')
    & curl.exe -s -i --max-time 15 @curlArgs --output $path
    Write-Output ("=== " + $name + " (curl exit " + $LASTEXITCODE + ") ===")
    if (Test-Path $path) { Get-Content -Raw -Encoding UTF8 $path }
}

Req '01_employees_no_auth' @("$base/api/employees")
Req '02_events_no_auth' @("$base/api/events")
Req '03_status_no_auth' @("$base/api/status")
Req '04_face_live_no_auth' @("$base/api/face/live")
Req '05_cors_get_evil_origin' @('-H', 'Origin: http://evil.example', "$base/api/employees")
Req '06_cors_preflight_delete' @('-X', 'OPTIONS', '-H', 'Origin: http://evil.example', '-H', 'Access-Control-Request-Method: DELETE', '-H', 'Access-Control-Request-Headers: content-type', "$base/api/employees/E10001")
Req '07_delete_employee_no_auth' @('-X', 'DELETE', "$base/api/employees/E10002")
Req '08_employees_after_delete' @("$base/api/employees")
Req '09_recognition_false_no_auth' @('-X', 'POST', "$base/api/recognition/false")
Req '10_recognition_true_no_auth' @('-X', 'POST', "$base/api/recognition/true")
Req '11_camera_stop_no_auth' @('-X', 'POST', "$base/api/camera/stop")
Req '12_enroll_camera_no_auth' @('-X', 'POST', '-H', 'Content-Type: application/json', '-d', '{"employeeId":"E10001","name":"audit-test"}', "$base/api/enroll/camera")
Req '13_enable_employee_cloud_off' @('-X', 'PATCH', '-H', 'Content-Type: application/json', '-d', '{"employeeId":"E10001"}', "$base/api/employees/enable")
Req '14_page_bad_status' @("$base/api/employees/page?status=${'active'}%27%20OR%20%271%27%3D%271&page=1&size=10")
Req '15_page_bad_page' @("$base/api/employees/page?status=all&page=abc&size=10")
Req '16_page_bad_size' @("$base/api/employees/page?status=all&page=1&size=0")
Req '17_page_boundary' @("$base/api/employees/page?status=all&page=2147483647&size=100")
Req '18_unknown_api' @("$base/api/no-such-endpoint")
Req '19_h2_console' @("$base/h2-console/")
Req '20_actuator' @("$base/actuator")
Req '21_config_leak' @("$base/config/env.ps1")
Req '22_path_traversal_static' @("$base/%2e%2e/%2e%2e/config/env.ps1")
Req '23_path_traversal_encoded' @("$base/static/%2e%2e%2f%2e%2e%2fconfig%2fenv.ps1")
Req '24_upload_invalid_file' @('-X', 'POST', '-F', 'employeeId=E10001', '-F', 'name=audit', '-F', "file=@$PSScriptRoot\notimage.txt;type=image/jpeg", "$base/api/enroll/photo")
Req '25_face_check_no_cache' @('-X', 'POST', '-F', "file=@$PSScriptRoot\notimage.txt;type=image/jpeg", "$base/api/face/check")
Req '26_page_all' @("$base/api/employees/page?status=all&page=1&size=100")
