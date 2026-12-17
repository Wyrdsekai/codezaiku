# CodeZaiku one-line installer for Windows.
#
# ASCII ONLY, deliberately. Windows PowerShell 5.1 reads a BOM-less .ps1 in the system
# codepage, so a UTF-8 em-dash arrives as mojibake that injects a stray quote and breaks
# string parsing several lines later. Measured: this script failed with
# 'The string is missing the terminator' on a line whose only sin was punctuation.
#
#   irm https://codezaiku.org/install.ps1 | iex
#
# Downloads the release tarball from GitHub, VERIFIES it against the release's own SHA256SUMS, and
# installs it. Only this script comes from wherever you fetched it -- the artifact and the checksums
# both come from the same GitHub release, so this script cannot hand you a payload those checksums
# do not match. Fetching it, reading it, then running it is the better habit.
#
#   $env:CODEZAIKU_VERSION = '0.1.0'    a specific release instead of the latest
#   $env:CODEZAIKU_PREFIX  = 'C:\Tools' where to install (default: %LOCALAPPDATA%\Programs)
$ErrorActionPreference = 'Stop'

$repo = 'Wyrdsekai/codezaiku'
$base = $env:CODEZAIKU_DOWNLOAD_BASE          # test hook; empty means GitHub
$prefix = if ($env:CODEZAIKU_PREFIX) { $env:CODEZAIKU_PREFIX }
          else { Join-Path $env:LOCALAPPDATA 'Programs' }

# NOT Write-Error. That renders a full PowerShell error record -- 'Die : codezaiku: java not
# found', then 'At line:28 char:19', a source excerpt with a squiggle, and a CategoryInfo block.
# For an installer it is the first thing a new user ever sees from us, and it reads as the script
# crashing rather than as the one-line prerequisite check it is. Measured on Windows 11 against the
# published 0.1.0 script. The shell installer's `die` has always printed one line to stderr; this
# is the odd one out.
function Die($m) { [Console]::Error.WriteLine("codezaiku: $m"); exit 1 }

# Java 21 or newer on the machine gets the small tarball. Without it -- or with $env:CODEZAIKU_RUNTIME set -- the
# x64 build that carries its own Java runtime is installed instead, when the release has one.
$javaOk = $false; $jv = 0
$java = Get-Command java -ErrorAction SilentlyContinue
if ($java) {
    # java writes its version to STDERR, and with ErrorActionPreference=Stop PowerShell treats any
    # native stderr output as a terminating error -- so probing the JDK aborted the installer on a
    # perfectly good JDK. Relax the preference for this one call, not for the whole script.
    $jvLine = & { $ErrorActionPreference = 'Continue'; (& java -version) 2>&1 | Select-Object -First 1 }
    $jv = "$jvLine" -replace '.*version "(\d+).*', '$1'
    if ([int]$jv -ge 21) { $javaOk = $true }
}
function NoJava { if (-not $java) { Die 'java not found -- CodeZaiku needs a JRE or JDK 21 or newer on PATH' } else { Die "java $jv found -- CodeZaiku needs 21 or newer" } }
$runtime = ''
if ($env:CODEZAIKU_RUNTIME -or -not $javaOk) {
    $arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture
    if ("$arch" -eq 'X64') { $runtime = 'windows-x64' } else { NoJava }
}

# The harness shells out through bash, and Git for Windows supplies it. Without it the install
# succeeds and every command that touches the shell fails later -- say so now, not then.
if (-not (Test-Path 'C:\Program Files\Git\bin\bash.exe')) {
    Write-Warning 'Git for Windows was not found. CodeZaiku shells out through its bash; install it from https://git-scm.com/download/win or most commands will fail.'
}

$ver = $env:CODEZAIKU_VERSION
if (-not $ver -and -not $base) {
    $rel = Invoke-RestMethod "https://api.github.com/repos/$repo/releases/latest"
    $ver = $rel.tag_name -replace '^v', ''
    if (-not $ver) { Die 'could not determine the latest release -- set CODEZAIKU_VERSION' }
}
if (-not $base) { $base = "https://github.com/$repo/releases/download/v$ver" }

$tar = "codezaiku-$ver.tar.gz"
if ($runtime) { $tar = "codezaiku-$ver-$runtime.tar.gz"; Write-Host "codezaiku: installing the $runtime build, which carries its own Java runtime" }
$tmp = Join-Path ([System.IO.Path]::GetTempPath()) ("codezaiku-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path $tmp | Out-Null
try {
    Write-Host "codezaiku: downloading $tar"
    try { Invoke-WebRequest "$base/$tar" -OutFile "$tmp\$tar" -UseBasicParsing }
    catch { if ($runtime) { [Console]::Error.WriteLine("codezaiku: this release has no build with its own runtime for $runtime ($base/$tar)"); NoJava } else { Die "download failed: $base/$tar ($_)" } }
    Invoke-WebRequest "$base/SHA256SUMS" -OutFile "$tmp\SHA256SUMS" -UseBasicParsing

    # An artifact that does not match is not installed: a partial download and a substituted one
    # look identical until you check.
    $line = Get-Content "$tmp\SHA256SUMS" | Where-Object { $_ -match [regex]::Escape($tar) } | Select-Object -First 1
    if (-not $line) { Die "$tar is not listed in SHA256SUMS" }
    $expect = ($line -split '\s+')[0].ToLower()
    $actual = (Get-FileHash "$tmp\$tar" -Algorithm SHA256).Hash.ToLower()
    if ($expect -ne $actual) { Die "checksum mismatch for $tar -- refusing to install`n  expected $expect`n  got      $actual" }
    Write-Host 'codezaiku: checksum verified'

    # The release goes in beside any version installed before, in versions\<version>, and current.txt names it; the
    # launcher in bin\ runs the version current.txt names. A CodeZaiku running now keeps its own files to its end, and
    # CodeZaiku's own updates install the same way. An install of the old layout (bin\ and lib\ at the top) is cleared
    # first. Windows refuses to rename a folder a running program uses, so lib\ is renamed before anything is removed: when
    # CodeZaiku runs from it, nothing has changed and the script says to close it.
    $dest = Join-Path $prefix 'codezaiku'
    $versions = Join-Path $dest 'versions'
    $busy = "could not replace the installed CodeZaiku in $dest; close every program that runs it (a terminal, an editor's agent) and run this again"
    if (Test-Path (Join-Path $dest 'lib')) {
        $aside = 'lib.old-' + [guid]::NewGuid()
        try { Rename-Item (Join-Path $dest 'lib') $aside } catch { Die $busy }
        foreach ($n in @($aside, 'bin', 'jre', 'ops-knowledge', 'knowledge-packs', 'README.md', 'LICENSE')) { $p = Join-Path $dest $n; if (Test-Path $p) { Remove-Item -Recurse -Force $p -ErrorAction SilentlyContinue } }
    }
    New-Item -ItemType Directory -Path $versions -Force | Out-Null
    $part = Join-Path $dest ('.install-' + [guid]::NewGuid())
    New-Item -ItemType Directory -Path $part | Out-Null
    try {
        tar -xzf "$tmp\$tar" -C $part           # unpacks a top-level 'codezaiku'
        $here = Join-Path $versions $ver
        if (Test-Path $here) {
            # the same version again: renamed aside first, which Windows refuses while it runs
            $old = Join-Path $versions ('.' + $ver + '.old-' + [guid]::NewGuid())
            try { Rename-Item $here (Split-Path -Leaf $old) } catch { Die $busy }
            Remove-Item -Recurse -Force $old -ErrorAction SilentlyContinue
        }
        Move-Item (Join-Path $part 'codezaiku') $here
        New-Item -ItemType File -Path (Join-Path $here '.in-use') -Force | Out-Null
    } finally { Remove-Item -Recurse -Force $part -ErrorAction SilentlyContinue }
    Remove-Item -Force (Join-Path $dest '.installed-by') -ErrorAction SilentlyContinue
    [System.IO.File]::WriteAllText((Join-Path $dest 'current.txt'), "$ver`r`n", [System.Text.Encoding]::ASCII)

    $bin = Join-Path $dest 'bin'
    New-Item -ItemType Directory -Path $bin -Force | Out-Null
    $launcher = @(
        '@echo off',
        'rem CodeZaiku: runs the version that current.txt names. An update installs a new version beside it in versions\ and rewrites the name.',
        'setlocal',
        'set "CZ_ROOT=%~dp0.."',
        'set /p CZ_VERSION=<"%CZ_ROOT%\current.txt"',
        'endlocal & call "%~dp0..\versions\%CZ_VERSION%\bin\codezaiku.bat" %*',
        'exit /b %ERRORLEVEL%',
        '') -join "`r`n"
    [System.IO.File]::WriteAllText((Join-Path $bin 'codezaiku.bat'), $launcher, [System.Text.Encoding]::ASCII)
    # and for Git Bash, which runs neither a .bat nor a C:\ path
    $sh = @(
        '#!/bin/sh',
        '# CodeZaiku: runs the version that current.txt names, from Git Bash. An update installs a new version beside it in versions/ and rewrites the name.',
        'root=$(cd "$(dirname "$0")/.." && pwd) || exit 1',
        'v=$(tr -d ''\r\n'' < "$root/current.txt")',
        'exec "$root/versions/$v/bin/codezaiku" "$@"',
        '') -join "`n"
    [System.IO.File]::WriteAllText((Join-Path $bin 'codezaiku'), $sh, [System.Text.Encoding]::ASCII)
    $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
    if ($userPath -notlike "*$bin*") {
        [Environment]::SetEnvironmentVariable('Path', "$bin;$userPath", 'User')
        Write-Host "codezaiku: added $bin to your user PATH (open a new terminal to pick it up)"
    }
    Write-Host "codezaiku: installed $dest"
    & "$bin\codezaiku.bat" --version
    Write-Host "`nCodeZaiku updates itself: once a day it looks for a new release, installs it beside the version that runs,"
    Write-Host "and the next start runs it. To turn this off: codezaiku update auto off"
    # DO_NOT_TRACK on the install command: the install count is off before the program makes its first check (0.3.26)
    if ($env:DO_NOT_TRACK -and $env:DO_NOT_TRACK -ne '0') { & "$bin\codezaiku.bat" config set install_count off | Out-Null }
    # what the program's check for a newer version sends, and why: said here, and by the program itself before it sends anything
    Write-Host ''
    Write-Host 'CodeZaiku checks codezaiku.org for a newer version once a day (sooner only to try again after a check that'
    Write-Host 'failed), and when you run codezaiku update. The check sends the version you run and your system (such as Linux'
    Write-Host 'on x64). When the site does not answer, and once a week, GitHub is asked for the latest release as well. When'
    Write-Host 'CodeZaiku is installed, when it updates, and once a month after that, the check to codezaiku.org also sends a'
    Write-Host 'random id made for this install, at most once a day. The site notes the country the request came from and keeps'
    Write-Host 'it with the id. It does not keep your IP address: the web server''s log holds a shortened address, enough for the'
    Write-Host 'country, for 14 days. We count installs in use by version, system and country to know which versions and systems'
    Write-Host 'to keep supporting and how fast a fix reaches people. Nothing of your projects, your models or your jobs is sent.'
    Write-Host 'To turn the count off: codezaiku config set install_count off (or set DO_NOT_TRACK=1).'
    Write-Host 'What is kept, and for how long: https://codezaiku.org/privacy.html'
    Write-Host "`nnext:  codezaiku setup       # the model, web search and your editors agent, in a few questions"
} finally {
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
}
