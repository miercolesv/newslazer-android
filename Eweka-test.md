# Check an Eweka connection

Use JDK 17 and run these commands from the project root. The first command compiles the Java checks. The second runs the diagnostic with simulated replies and requires no account.

```powershell
.\gradlew.bat compileJvmChecks
java -cp "build/jvm-checks;app/libs/*" org.newslazer.mobile.EwekaCheck offline
```

On macOS or Linux, use `./gradlew` and replace the semicolon in the classpath with a colon.

## Live check

Run this in an interactive terminal. Enter your Eweka username and password when prompted. The password stays hidden.

```powershell
java -cp "build/jvm-checks;app/libs/*" org.newslazer.mobile.EwekaCheck prompt 563 comp.lang.java.programmer
```

The check signs in over TLS to `news.eweka.nl`, searches for the group, reads recent article headers, and downloads one text post. You can substitute port `443` or another newsgroup. A missing group or empty post can fail separately from sign-in.

## Optional NZB check

To check one binary segment, add a dash followed by the path to your own test NZB. The dash reserves the credential file argument while using the interactive prompt.

```powershell
java -cp "build/jvm-checks;app/libs/*" org.newslazer.mobile.EwekaCheck prompt 563 comp.lang.java.programmer - "sample.nzb"
```

Append `full 10` to download the whole set using up to 10 connections and test repair and extraction. This uses bandwidth and temporary disk space. The diagnostic discards the files when it finishes.
