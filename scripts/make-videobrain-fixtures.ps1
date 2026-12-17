# Recreate the offline teaching clips. Requires Windows SAPI and ffmpeg with libass.
param([string]$Ffmpeg="ffmpeg.exe")
$ErrorActionPreference="Stop"
$folder=Join-Path $PSScriptRoot "../test-fixtures/videobrain"
New-Item -Type Directory -Force -Path $folder|Out-Null
$items=@(
  @('A-Semaphore','01','Semaphore is based on AQS.','Semaphore 的内部同步器基于 AQS。','第一讲，信号量。Semaphore 的内部同步器基于 A Q S。同步器负责管理共享许可。'),
  @('B-AQS','02','AQS uses CAS.','AQS 使用 CAS 更新同步状态。','第二讲，同步状态。A Q S 使用 C A S 更新同步状态。比较并交换是一种原子操作。'),
  @('C-Glossary','03','AQS and CAS','本讲仅介绍 AQS 和 CAS 两个术语。','第三讲，术语索引。本讲仅介绍 A Q S 和 C A S 两个术语，供大家查阅。')
)
$work=Join-Path $env:TEMP ("vb-clips-"+[guid]::NewGuid().ToString('N'))
New-Item -Type Directory -Path $work|Out-Null
Push-Location $work
try{
  foreach($item in $items){
    $stem,$num,$en,$cn,$scriptText=$item
    $speaker=New-Object -ComObject SAPI.SpVoice
    $voice=$speaker.GetVoices("Language=804")
    if($voice.Count){$speaker.Voice=$voice.Item(0)}
    $stream=New-Object -ComObject SAPI.SpFileStream
    $stream.Open("$work/$stem.wav",3,$false)
    try{$speaker.AudioOutputStream=$stream;$null=$speaker.Speak($scriptText)}finally{$stream.Close()}
    @"
[Script Info]
ScriptType: v4.00+
PlayResX: 1280
PlayResY: 720
[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Head,Arial,31,&H0044D5CA,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,1,0,1,0,0,7,80,40,74,1
Style: Main,Arial,87,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,-1,0,0,0,100,100,0,0,1,0,0,7,78,26,260,1
Style: Sub,Microsoft YaHei,48,&H00EEEEEC,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,80,20,388,1
[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
Dialogue: 0,0:00:00.00,0:00:30.00,Head,,0,0,0,,JAVA     /     CONCURRENCY                                          LESSON    $num
Dialogue: 0,0:00:00.00,0:00:30.00,Main,,0,0,0,,$en
Dialogue: 0,0:00:00.00,0:00:30.00,Sub,,0,0,0,,$cn
"@|Set-Content "$stem.ass" -Encoding utf8
    & $Ffmpeg -v error -y -f lavfi -i 'color=c=0x131d26:s=1280x720:r=15:d=14' -i "$stem.wav" -vf "drawbox=x=80:y=178:w=1120:h=2:color=0x536571:t=fill,drawbox=x=80:y=585:w=126:h=6:color=0xcad544:t=fill,ass=$stem.ass" -af apad -t 14 -ar 24000 -c:a aac -c:v libx264 -pix_fmt yuv420p -movflags +faststart "$folder/$stem.mp4"
    if($LASTEXITCODE -ne 0){throw "Cannot render $stem"}
  }
}finally{Pop-Location}
Get-ChildItem -LiteralPath $folder -Filter '*.mp4' |Select-Object Name,Length
