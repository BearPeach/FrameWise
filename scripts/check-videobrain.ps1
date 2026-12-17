# PowerShell 7, local disposable account with the three demo clips already indexed.
# Reads existing media; creates then removes ONLY the scratch library it owns.
param(
  [Parameter(Mandatory)][string]$LoginFile,
  [Parameter(Mandatory)][long]$LibraryId
)
$ErrorActionPreference='Stop'
$base='http://127.0.0.1:5173'
$api="$base/analysis/kb"
$login=Invoke-RestMethod "$base/user/login" -Method Post -Body (Get-Content -LiteralPath $LoginFile -Raw) -ContentType application/json
if(!$login.data.token){throw 'Sign-in failed'}
$h=@{Authorization="Bearer $($login.data.token)"}
function Invoke-BrainCheck([string]$path,$payload=$null,[string]$method='POST'){
    $argsForApi=@{Uri="$api/$path";Headers=$h;Method=$method;ContentType='application/json; charset=utf-8';TimeoutSec=60}
    if($null -ne $payload){$argsForApi.Body=($payload|ConvertTo-Json -Compress -Depth 7)}
    $r=Invoke-RestMethod @argsForApi
    if($r.code -ne 0){throw $r.message}
    return $r.data
}
function Assert-BrainCheck($ok,[string]$label) {
    if(!$ok){throw "FAILED $label"}
    Write-Host "PASS $label"
}
function Test-BrainRejection([string]$path,$body) {
    $response=Invoke-WebRequest "$api/$path" -Headers $h -Method Post -ContentType application/json -Body ($body|ConvertTo-Json -Compress) -SkipHttpErrorCheck
    return $response.StatusCode -in @(400,403,404)
}
$created=$null
try{
    $library=(Invoke-BrainCheck libraries $null GET)|Where-Object id -eq $LibraryId
    $ids=@(foreach($name in 'A-Semaphore.mp4','B-AQS.mp4','C-Glossary.mp4'){
        $matchesInLib=@($library.members|Where-Object title -eq $name)
        if($matchesInLib.Count -ne 1){throw "Expected one $name in the supplied library"}
        [long]$matchesInLib[0].mediaId
    })
    $a,$b,$c=$ids
    $created=(Invoke-BrainCheck libraries @{name='vb-check-'+[guid]::NewGuid().ToString('N')}).id
    if(!$created -or $created -eq $LibraryId){throw 'Missing test library ID'}
    $null=Invoke-BrainCheck "$created/rename" @{name="FrameWise 检查 $created"}
    1..2|ForEach-Object {$null=Invoke-BrainCheck "$created/members" @{mediaIds=$ids}}
    for($i=0;$i -lt 60;$i++){
        $copy=(Invoke-BrainCheck libraries $null GET)|Where-Object id -eq $created
        if($copy.members.Count -eq 3 -and !($copy.members|Where-Object graphStatus -ne READY)){break}
        Start-Sleep 1
    }
    Assert-BrainCheck ($copy.members.Count -eq 3 -and $copy.name -eq "FrameWise 检查 $created") 'rename and idempotent membership'
    Assert-BrainCheck (!(Compare-Object ($library.members|Where-Object mediaId -in $ids|ForEach-Object version) $copy.members.version)) 'immutable versions shared between libraries'
    Assert-BrainCheck (Test-BrainRejection "$created/search" @{mediaIds=@();query='x'}) 'empty selection rejected'
    $question='Semaphore 和 CAS 有什么联系？'
    $body=@{mediaIds=@($a,$b);query=$question;mode='AUTO';rerank=$true}
    $ab=Invoke-BrainCheck "$created/search" $body
    $path=$ab.graph.paths|Where-Object {$_.edgeIds.Count -eq 2}|Select-Object -First 1
    Assert-BrainCheck ($path -and 'INFERENCE' -in $ab.claims.kind) 'two-hop inference'
    Assert-BrainCheck ($ab.graph.paths.Count -eq 1 -and $ab.graph.edges.Count -eq 2) 'duplicate ASR / OCR facts collapsed'
    $played=@()
    foreach($id in $path.evidenceIds){
        $e=$ab.graph.evidence|Where-Object id -ceq $id
        $playBody=@{mediaIds=$body.mediaIds;mediaId=$e.mediaId;segmentId=$e.segmentId;version=$e.version}
        $p=Invoke-BrainCheck "$created/play" $playBody
        Assert-BrainCheck ($e.id -cin $p.segments.id -and ([uri]$p.url).Host -in '127.0.0.1','localhost') 'playback bound to source'
        $r=Invoke-WebRequest $p.url -Headers @{Range='bytes=0-63'} -TimeoutSec 8
        Assert-BrainCheck ($r.StatusCode -eq 206 -and $r.RawContentLength -eq 64) 'video byte range'
        $played+=$e.mediaId
    }
    Assert-BrainCheck (($played -join ',') -eq "$a,$b") 'same-timestamp courses play in path order'
    $ac=Invoke-BrainCheck "$created/search" @{mediaIds=@($a,$c);query=$question}
    Assert-BrainCheck (!$ac.graph.paths.Count -and $b -notin $ac.hits.mediaId -and 'GAP' -in $ac.claims.kind) 'co-occurrence does not supply a missing hop'
    $precise=Invoke-BrainCheck "$created/search" @{mediaIds=$ids;query='Semaphore';mode='TEXT'}
    Assert-BrainCheck ($precise.hits[0].mediaId -eq $a) 'exact term BM25'
    $compare=Invoke-BrainCheck "$created/search" @{mediaIds=@($a,$b);query='对比 Semaphore';mode='TEXT'}
    Assert-BrainCheck ('GAP' -in $compare.claims.kind -and $a -in $compare.hits.mediaId) 'comparison identifies the missing course'
    $absent=Invoke-BrainCheck "$created/search" @{mediaIds=$ids;query='量子隧穿效应';mode='TEXT'}
    Assert-BrainCheck ('REFUSAL' -in $absent.claims.kind) 'unrelated question refused'
    $fused=Invoke-BrainCheck "$created/search" @{mediaIds=$ids;query='信号量的内部同步器';mode='HYBRID'}
    Assert-BrainCheck ($fused.hits[0].mediaId -eq $a -and $fused.hits[0].vectorRank -and $fused.hits[0].textRank) 'hybrid RRF and real vector rank'
    $null=Invoke-BrainCheck "$created/members/$b" $null DELETE
    Assert-BrainCheck (Test-BrainRejection "$created/play" $playBody) 'old playback reference revoked'
    Assert-BrainCheck (Test-BrainRejection "$created/search" $body) 'removed course cannot reenter through old selection'
    $null=Invoke-BrainCheck "$LibraryId/play" $playBody
    Assert-BrainCheck $true 'other library still plays B'
}finally{
    try{
        if($created -and $created -ne $LibraryId){$null=Invoke-BrainCheck "$created" $null DELETE}
    }finally{$null=Invoke-RestMethod "$base/user/logout" -Method Post -Headers $h}
}
