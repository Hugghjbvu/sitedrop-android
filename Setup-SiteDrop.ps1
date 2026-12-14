# Run once from Windows PowerShell as your normal user.
# Creates a non-public signing identity in CurrentUser, plus an encrypted backup.
$ErrorActionPreference = 'Stop'
$repo = 'Hugghjbvu/sitedrop-android'
$name = 'SiteDrop Android Release'
$found = @(Get-ChildItem Cert:\CurrentUser\My | Where-Object { $_.FriendlyName -eq $name -and $_.HasPrivateKey })
if ($found.Count -gt 1) { throw 'Multiple signing identities. Stop and check your certificate store.' }
if ($found.Count -eq 1) {
    $cert = $found[0]
} else {
    Write-Host 'Only run this on your own PC for the first setup. Never replace an existing SITEDROP_SIGNING secret.'
    if ((Read-Host 'Type CREATE to make a new signing identity') -cne 'CREATE') { return }
    $cert = New-SelfSignedCertificate -Type Custom -Subject 'CN=SiteDrop Android' -FriendlyName $name -CertStoreLocation Cert:\CurrentUser\My -KeyAlgorithm RSA -KeyLength 3072 -HashAlgorithm SHA256 -KeyUsage DigitalSignature -KeyExportPolicy Exportable -NotAfter (Get-Date).AddYears(35)
}
$dir = Join-Path $env:LOCALAPPDATA 'SiteDropSigning'
New-Item -Type Directory -Force -Path $dir | Out-Null
$backup = Join-Path $dir ($cert.Thumbprint + '.pfx')
if (!(Test-Path $backup)) {
    $backupPass = Read-Host 'Choose a strong BACKUP password and save it in your password manager' -AsSecureString
    if ($backupPass.Length -lt 14) { throw 'Use at least 14 characters for your backup. Run this again on the same PC.' }
    Export-PfxCertificate -Cert $cert -FilePath $backup -Password $backupPass -ChainOption EndEntityCertOnly | Out-Null
}
Write-Host "Keep an offline copy of this encrypted backup: $backup"
$random = New-Object byte[] 32
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($random)
$rng.Dispose()
$password = [BitConverter]::ToString($random).Replace('-','')
$bytes = $cert.Export([Security.Cryptography.X509Certificates.X509ContentType]::Pfx, $password)
$bundle = $password + ':' + [Convert]::ToBase64String($bytes)
try {
    if (Get-Command gh -ErrorAction SilentlyContinue) {
        $names = gh secret list --repo $repo --json name --jq '.[].name'
        if ($LASTEXITCODE -eq 0) {
            if ($names -contains 'SITEDROP_SIGNING') { throw 'Secret already exists. It was not overwritten.' }
            $bundle | gh secret set SITEDROP_SIGNING --repo $repo
            if ($LASTEXITCODE -ne 0) { throw 'Could not set secret. Check repository permissions.' }
            Write-Host 'SITEDROP_SIGNING saved. Keep the encrypted backup.'
            return
        }
    }
    Start-Process "https://github.com/$repo/settings/secrets/actions/new"
    Write-Host 'On GitHub, enter SITEDROP_SIGNING as Name. Do not replace an existing secret.'
    Write-Host 'Disable clipboard sync/history first. Never paste this value into chat, logs or a public file.'
    if ((Read-Host 'Type COPY when the GitHub Secret box is ready') -cne 'COPY') { return }
    Set-Clipboard -Value $bundle
    try {
        Read-Host 'Paste into the Secret box, click Add secret and press Enter here to clear clipboard' | Out-Null
    } finally {
        if ((Get-Clipboard -Raw) -eq $bundle) { Set-Clipboard -Value 'Cleared' }
    }
} finally {
    [Array]::Clear($bytes,0,$bytes.Length)
    Remove-Variable bundle,password,bytes,random -ErrorAction SilentlyContinue
}
