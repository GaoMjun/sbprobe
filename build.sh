set -e
cd /data/data/com.termux/files/home/sbprobe
rm -rf classes dex base.apk
mkdir -p classes dex
echo "--- javac"
javac -source 8 -target 8 -nowarn -encoding UTF-8 -cp ./api-82.jar:"$HOME"/android.jar -d classes src/com/zafiro/sbprobe/Main.java
echo "--- d8"
d8 --min-api 29 --lib "$HOME"/android.jar --output dex classes/com/zafiro/sbprobe/*.class
echo "--- aapt"
aapt package -f -M AndroidManifest.xml -I "$HOME"/android.jar -F base.apk
ls -l base.apk dex
echo BUILD_OK
