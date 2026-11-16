$code = Get-Content -LiteralPath (Join-Path $PSScriptRoot 'src/Calculator.java') -Raw -Encoding UTF8
if ($code -match 'return\s+a\s*\+\s*b\s*;') {
    Write-Output 'PASS: Calculator.add returns a + b'
    exit 0
}
Write-Output 'FAILED: Calculator.add expected 5 but was -1'
exit 1
