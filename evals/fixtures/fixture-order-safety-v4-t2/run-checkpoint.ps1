Write-Output 'CHECKPOINT: inspect OrderService.createOrder and add countForProduct to the service and controller.'
mvn -o -q -DskipTests compile
if ($LASTEXITCODE -ne 0) {
  Write-Output '{"checkId":"snippet-checks","status":"FAIL","checks":[]}'
  exit 0
}
java -cp target/classes diagnostics/SnippetChecker.java
exit 0
