# HoshRang Paint Scanner

A native Kotlin Android prototype for live optical inspection of automotive paint surfaces.

- CameraX live preview and on-device frame analysis
- Detect, reference-based Color Difference, Surface, Gloss and Invert modes
- Reference locking, sensitivity, torch, Capture, local history, labels and sharing
- GitHub Actions workflow builds a debug APK without Android Studio or local Android SDK

**Important:** This is an independent implementation inspired by the publicly described feature set of XralIQ. It does not contain XralIQ's proprietary code or models. Multi-angle mode currently uses 2D translation-only visual frame alignment, not ARCore 6-DoF pose tracking or calibrated 3D surface reconstruction. The image-processing scores are not probabilities of repainting and are not paint-thickness measurements.

See [README_FA.md](README_FA.md) for the Persian installation guide and [BUILD_NOTES_FA.md](BUILD_NOTES_FA.md) for the acceptance checklist and known limitations.
