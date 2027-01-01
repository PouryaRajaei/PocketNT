# Check the actual packaged AArch64 ELF files, including prebuilt dependencies.
param([Parameter(Mandatory)][string]$Apk)
$ErrorActionPreference = 'Stop'
$zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path $Apk).Path)
try {
    $libs = @($zip.Entries | Where-Object FullName -Like 'lib/arm64-v8a/*.so')
    if (!$libs.Count) { throw 'No arm64-v8a libraries' }
    foreach ($lib in $libs) {
        $stream = $lib.Open()
        $buf = [IO.MemoryStream]::new()
        try {
            $stream.CopyTo($buf)
            $bytes = $buf.GetBuffer()
            if ([BitConverter]::ToUInt32($bytes,0) -ne 0x464c457f -or $bytes[4] -ne 2 -or $bytes[5] -ne 1) {
                throw "Expected ELF64 little endian in $lib"
            }
            $pos = [BitConverter]::ToUInt64($bytes,32)
            $stride = [BitConverter]::ToUInt16($bytes,54)
            $count = [BitConverter]::ToUInt16($bytes,56)
            $loads = 0
            for ($i=0; $i -lt $count; $i++) {
                $p = $pos + $i * $stride
                if ([BitConverter]::ToUInt32($bytes,$p) -ne 1) { continue }
                $loads++
                $offset = [BitConverter]::ToUInt64($bytes,$p+8)
                $address = [BitConverter]::ToUInt64($bytes,$p+16)
                $align = [BitConverter]::ToUInt64($bytes,$p+48)
                if ($align -lt 16384 -or ($offset % 16384) -ne ($address % 16384)) {
                    throw "$lib PT_LOAD $i is not 16 KB aligned (alignment $align)"
                }
            }
            if (!$loads) { throw "No PT_LOAD headers in $lib" }
        } finally { $stream.Dispose(); $buf.Dispose() }
    }
    Write-Host "Verified 16 KB ELF alignment in $($libs.Count) arm64 libraries."
} finally { $zip.Dispose() }
