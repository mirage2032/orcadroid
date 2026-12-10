# OrcaDroid builds. APKs land in dist/ (named with the app version), so a later build does not overwrite
# the copy you shared.
#
#   make debug     debug APK, for development (signed with this machine's debug key, installable)
#   make install   debug APK onto a device: make install DEVICE=<adb serial> (default: the only one connected)
#   make run       install, then start the app
#   make parity    slice tools/parity_*.3mf and .case in desktop Orca and in the app, compare (run before a version bump):
#                  a tower, two filaments with a prime tower, an object setting with a layer custom G-code
#   make release   release APK, unsigned: Android will not install it until it is signed with a release key
#   make clean     remove Gradle outputs and dist/

GRADLE  := ./gradlew
VERSION := $(shell sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
ADB     := adb $(if $(DEVICE),-s $(DEVICE))
DIST    := dist

.PHONY: debug install run parity release clean help
.DEFAULT_GOAL := help

help:
	@sed -n 's/^#   //p' Makefile

# Packaged from scratch: Gradle's incremental debug packaging leaves the old copy of each replaced file inside the APK
# (the 66 MB native library after every native change), which grows it far past the release size.
debug:
	rm -f app/build/outputs/apk/debug/app-debug.apk
	$(GRADLE) assembleDebug
	@mkdir -p $(DIST)
	cp app/build/outputs/apk/debug/app-debug.apk $(DIST)/OrcaDroid-$(VERSION)-debug.apk
	@echo "-> $(DIST)/OrcaDroid-$(VERSION)-debug.apk"

install: debug
	$(ADB) install -r $(DIST)/OrcaDroid-$(VERSION)-debug.apk

run: install
	$(ADB) shell am start -n app.orcadroid/.MainActivity

parity: install
	for p in tools/parity_*.3mf tools/parity_*.case; do echo "== $$p"; tools/parity.sh $$p $(or $(DEVICE),emulator-5554) || exit 1; done

# shortcut: no signing config yet; when there is a release key, sign here (apksigner) or add a signingConfig.
release:
	$(GRADLE) assembleRelease
	@mkdir -p $(DIST)
	cp app/build/outputs/apk/release/app-release-unsigned.apk $(DIST)/OrcaDroid-$(VERSION)-release-unsigned.apk
	@echo "-> $(DIST)/OrcaDroid-$(VERSION)-release-unsigned.apk (unsigned: sign it before installing or sharing)"

clean:
	$(GRADLE) clean
	rm -rf $(DIST)
