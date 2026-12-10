set -e
cd /data/data/com.termux/files/home/sbprobe
cp -f base.apk out.apk
cp -f dex/classes.dex ./classes.dex
jar uf out.apk classes.dex assets/xposed_init
ls -l out.apk
if [ ! -f sb.keystore ]; then
  keytool -genkeypair -keystore sb.keystore -storepass android -keypass android -alias sb -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=SBProbe,O=Zafiro"
fi
zipalign -f 4 out.apk aligned.apk
apksigner sign --ks sb.keystore --ks-pass pass:android --key-pass pass:android --out signed.apk aligned.apk
apksigner verify --print-certs signed.apk | head -4
ls -l signed.apk
echo PKG_OK
