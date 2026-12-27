11s
Run gradle assembleDebug --no-daemon
To honour the JVM settings for this build a single-use Daemon process will be forked. For more on this, please refer to https://docs.gradle.org/8.7/userguide/gradle_daemon.html#sec:disabling_the_daemon in the Gradle documentation.
Daemon will be stopped at the end of the build 
Warning: SDK processing. This version only understands SDK XML versions up to 3 but an SDK XML file of version 4 was encountered. This can happen if you use versions of Android Studio and the command-line tools that were released at different times.
> Task :app:preBuild UP-TO-DATE
> Task :app:preDebugBuild UP-TO-DATE
> Task :app:mergeDebugNativeDebugMetadata NO-SOURCE
> Task :app:javaPreCompileDebug
> Task :app:generateDebugResValues
> Task :app:checkDebugAarMetadata
> Task :app:mapDebugSourceSetPaths
> Task :app:generateDebugResources
> Task :app:packageDebugResources
> Task :app:createDebugCompatibleScreenManifests
> Task :app:extractDeepLinksDebug
> Task :app:parseDebugLocalResources
> Task :app:processDebugMainManifest
> Task :app:mergeDebugResources
> Task :app:processDebugManifest
> Task :app:mergeDebugShaders
> Task :app:compileDebugShaders NO-SOURCE
> Task :app:generateDebugAssets UP-TO-DATE
> Task :app:mergeDebugAssets
> Task :app:desugarDebugFileDependencies
> Task :app:processDebugManifestForPackage
> Task :app:compressDebugAssets
> Task :app:processDebugJavaRes NO-SOURCE
> Task :app:mergeDebugJniLibFolders
> Task :app:checkDebugDuplicateClasses
> Task :app:mergeDebugNativeLibs NO-SOURCE
> Task :app:mergeLibDexDebug
> Task :app:stripDebugDebugSymbols NO-SOURCE
> Task :app:processDebugResources
> Task :app:mergeDebugJavaResource
> Task :app:validateSigningDebug

/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BleBankManager.java:79: error: cannot find symbol
> Task :app:compileDebugJavaWithJavac FAILED
    public BankData getBankData(int bankIndex) {
           ^
  symbol:   class BankData
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BleBankManager.java:118: error: cannot find symbol
        private final BankData bankData;
                      ^
  symbol:   class BankData
  location: class BleBankManager.BankConnection
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BleBankManager.java:163: error: cannot find symbol
        public BankData getData() {
               ^
  symbol:   class BankData
  location: class BleBankManager.BankConnection
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BleBankManager.java:80: error: cannot find symbol
        if (bankIndex < 0 || bankIndex >= 4) return new BankData(bankIndex);
                                                        ^
  symbol:   class BankData
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BleBankManager.java:155: error: cannot find symbol
            this.bankData = new BankData(bankIndex);
                                ^
  symbol:   class BankData
  location: class BleBankManager.BankConnection
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BmsService.java:68: error: cannot find symbol
        BleBankManager.getInstance(this).init();
                      ^
  symbol:   method getInstance(BmsService)
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/LocalHttpServer.java:81: error: cannot find symbol
                String json = BleBankManager.getInstance(ctx).getStatusJson();
                                            ^
  symbol:   method getInstance(Context)
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/LocalHttpServer.java:84: error: cannot find symbol
                String json = BleBankManager.getInstance(ctx).getScanResultsJson();
                                            ^
  symbol:   method getInstance(Context)
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/LocalHttpServer.java:87: error: cannot find symbol
                BleBankManager.getInstance(ctx).startScan();
                              ^
  symbol:   method getInstance(Context)
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/LocalHttpServer.java:99: error: cannot find symbol
                        BleBankManager.getInstance(ctx).connectBank(b, mac, name);
                                      ^
  symbol:   method getInstance(Context)
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/LocalHttpServer.java:110: error: cannot find symbol
                    BleBankManager.getInstance(ctx).disconnectBank(b);
                                  ^
  symbol:   method getInstance(Context)
  location: class BleBankManager
/home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/LocalHttpServer.java:120: error: cannot find symbol
                String dbg = BleBankManager.getInstance(ctx).getDebugText();
                                           ^
  symbol:   method getInstance(Context)
  location: class BleBankManager
Note: /home/runner/work/jk-ess-server/jk-ess-server/app/src/main/java/com/jkess/server/BleBankManager.java uses or overrides a deprecated API.
Note: Recompile with -Xlint:deprecation for details.
12 errors


FAILURE: Build failed with an exception.
> Task :app:mergeExtDexDebug

* What went wrong:
Execution failed for task ':app:compileDebugJavaWithJavac'.
> Compilation failed; see the compiler error output for details.

* Try:
> Run with --info option to get more log output.
> Run with --scan to get full insights.

BUILD FAILED in 10s
gradle/actions: Writing build results to /home/runner/work/_temp/.gradle-actions/build-results/__run-1798393535942.json
24 actionable tasks: 24 executed
Error: Process completed with exit code 1.
