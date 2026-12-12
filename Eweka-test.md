# Local Eweka check

Use Windows PowerShell with a JDK 8 or later. Extract the entire ZIP first if using the standalone download. In the folder containing Test-Eweka.ps1, run

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\Test-Eweka.ps1
```

Enter your username and password in the terminal. The password stays hidden. This logs into news.eweka.nl on port 563, searches for comp.lang.java.programmer, reads recent headers and fetches one text post. A missing group or empty post can fail separately from login. The result is a desktop check of the Android app's shared Java code. It does not test the Android interface or a Newznab indexer.

If the initial header request gets NNTP 400, the client waits two seconds and tries the alternate command on a fresh TLS connection. The report names the command used. The optional NZB test opens a separate connection even if the group check failed. Options can be combined after the script name.

- `-SaveCredential` prompts locally and saves both fields encrypted with Windows DPAPI for your current Windows user in `%LOCALAPPDATA%\NewsLazerMobile\eweka.dpapi`. Run again to replace the saved login. This step does not contact Eweka.
- `-UseSaved` runs the test using the saved login. The Java process receives decrypted fields over standard input. Programs running under the same Windows account can potentially decrypt the file. Only run trusted copies of the diagnostic and its source files.
- `-ForgetCredential` deletes the encrypted login. If you previously created eweka.local.txt, remove that plaintext copy separately.
- Choose only one of the credential modes or `-SelfTest`. The latter uses scripted replies only and never reads credentials.
- `-Port 443` uses the alternative TLS port.
- `-Group alt.test` changes the group used for the article check.
- `-Nzb "C:\path\to\test.nzb"` downloads and decodes the first segment of the first file in your chosen NZB. Use a known test file. No downloaded content is saved.
- Add `-Full` to process **every file and segment** in that NZB. The test checks yEnc data, attempts PAR2 verification and recovery when available, then extracts supported archives. It uses real bandwidth and temporary disk space for both originals and extracted files. Files are discarded after the test, including on handled errors. Forced termination can leave temporary batches under build/eweka-check. No downloaded file is launched. Only use trusted test NZBs.
- `-UseFile` reads eweka.local.txt beside the script. Copy eweka.example.txt to that filename and replace line 1 with the username and line 2 with the password, without quotes, in UTF-8. This file is plaintext. Delete it after testing and never share it. The hidden prompt is preferable.

Share only the PASS, SKIP and FAIL lines. Do not send the credentials, an edited folder, or the NZB.

Full downloads use up to 10 concurrent NNTP connections. Use -Full -Connections 1 for a sequential comparison. Transfer timing includes login, decoding, staging and checksum verification, and excludes PAR2 and extraction. Running both modes downloads the release twice.
