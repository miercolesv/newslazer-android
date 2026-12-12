These offline dependencies support 7z downloads.

commons-compress-sevenz-1.21.jar contains an unmodified subset of the
Apache Commons Compress 1.21 classes distributed in Android SDK Command-line
Tools 12.0. The subset includes the SevenZFile class and its static dependency
closure, plus the channel used for split 7z files. It excludes other archive
readers such as Dump and Pack200. See the accompanying license and notice.

xz-java-1.10.jar contains the Java 8 classes for XZ for Java 1.10 from Android
Studio. Runtime-specific classes and Android Studio metadata were excluded.
See the accompanying license.
