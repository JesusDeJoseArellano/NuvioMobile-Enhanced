#!/bin/bash
# Builds the receiver APK with open-source tools only.
set -e
cd "$(dirname "$0")"; D=../deps; B=../build; rm -rf $B; mkdir -p $B/{aar,flat,gen,cls,dex}
export JAVA_TOOL_OPTIONS=
unzip -qo $D/aapt/*.jar -d $B/aapt2 && chmod +x $B/aapt2/aapt2; A=$B/aapt2/aapt2
# Android 15 from Maven Central: org.robolectric:android-all:15-robolectric-12650502
FW=$D/tools/android-all.jar; AJ=$FW
CP=$AJ; JARS=""; PK=""; OV=""
for a in $D/app/*.aar; do n=$(basename $a .aar); unzip -qo $a -d $B/aar/$n
  J=$B/aar/$n/classes.jar; [ -f $J ] && JARS="$JARS $J"; for l in $B/aar/$n/libs/*.jar; do [ -f $l ] && JARS="$JARS $l"; done
  if [ -n "$(ls -A $B/aar/$n/res 2>/dev/null)" ]; then $A compile --dir $B/aar/$n/res -o $B/flat/$n.zip; OV="$OV -R $B/flat/$n.zip"; fi
  [ -s $B/aar/$n/R.txt ] && PK="$PK:$(grep -o 'package="[^"]*"' $B/aar/$n/AndroidManifest.xml | cut -d'"' -f2)"; done
for j in $D/app/*.jar; do JARS="$JARS $j"; done
$A compile --dir res -o $B/flat/zz_app.zip
$A link -I $FW --manifest AndroidManifest.xml --java $B/gen --auto-add-overlay --extra-packages ${PK#:} --min-sdk-version 26 --target-sdk-version 34 --version-code 8 --version-name 3.5 -o $B/base.apk $OV -R $B/flat/zz_app.zip
javac -nowarn -Xlint:none --release 8 -cp "$(echo $AJ $JARS | tr ' ' ':')" -d $B/cls $(find src $B/gen -name '*.java')
(cd $B/cls && jar cf ../app.jar .)
java -cp $D/tools/r8-*.jar com.android.tools.r8.D8 --release --min-api 26 --lib $AJ --output $B/dex $B/app.jar $JARS 2>$B/d8.log || { tail -30 $B/d8.log; exit 1; }
cp $B/base.apk $B/u.apk; (cd $B/dex && zip -q ../u.apk *.dex)
mkdir -p $B/n/lib; for d in $B/aar/*/jni; do cp -r $d/. $B/n/lib/; done; rm -rf $B/n/lib/x86*; (cd $B/n && zip -qr ../u.apk lib)
zipalign -f -p 4 $B/u.apk $B/a.apk
[ -f ../key.jks ] || keytool -genkeypair -keystore ../key.jks -storepass android -alias k -keyalg RSA -keysize 2048 -validity 10000 -dname CN=LosslessCaster 2>/dev/null
apksigner sign --ks ../key.jks --ks-pass pass:android --out ../LosslessCasterTV.apk $B/a.apk
apksigner verify -v --min-sdk-version 26 ../LosslessCasterTV.apk | head -4; ls -la ../LosslessCasterTV.apk $B/dex
