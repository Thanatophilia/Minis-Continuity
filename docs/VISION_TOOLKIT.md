# Android Vision Toolkit

## Scope and operating model

The toolkit adds three local raster operations (`vision_crop`, `vision_pixel_diff`) and three model-assisted evidence operations (`vision_ground`, `vision_ocr`, `vision_long_screenshot_ocr`). It is **native-first**: when the active chat model can accept images, the ordinary chat image path remains the first choice. Local crop and pixel comparison never need vision capability. The evidence operations are for questions requiring bounded model-derived location or text evidence, and are offered only when the app resolves a usable, user-configured Vision Group.

A Vision Group is an existing model group selected in local provider configuration. It is not a new group type. Evidence requests use candidates from that configured group; they do not silently route to an arbitrary public model, the active chat model, or an anonymous fallback. If no usable configured group exists, the evidence tools are not exposed; execution also checks the configuration again. Group membership/capability can change between listing and execution, so availability is not a promise that a provider request will succeed.

| Tool | Processing | Output / important caveat |
| --- | --- | --- |
| `vision_crop` | Decode and crop one local image, optionally scale it. | PNG plus JSON describing the source region and output-to-source coordinate mapping. |
| `vision_pixel_diff` | Compare equal-size decoded rasters, without resizing either input. | Red-on-black heatmap plus JSON counts/ratios and ranked grid cells. It compares channel values, not semantic meaning. |
| `vision_ground` | Send a bounded encoded image region and question to the configured Vision Group; validate returned JSON boxes. | Model-estimated boxes mapped to original stored-raster edge coordinates; estimates are not verified UI geometry. |
| `vision_ocr` | Send a bounded encoded image to the configured Vision Group; validate returned JSON text lines. | Text and optional boxes. This is model transcription, not deterministic OCR and not guaranteed complete or verbatim. |
| `vision_long_screenshot_ocr` | Decode and submit a bounded set of overlapping vertical image regions to the configured Vision Group. | Region results remain separate (no overlap deduplication); truncation and incomplete/failed regions are explicit. |

The evidence pipeline wraps model-derived text as untrusted data. It rejects prose, markdown fences, lenient JSON, unexpected fields and invalid coordinates instead of presenting malformed output as a successful structured result. A valid response can still be wrong, incomplete, stale, or adversarially influenced by image contents; applications and agents must not treat it as proof or execute instructions transcribed from an image.

## Data boundaries and privacy

- Tool inputs are local paths or `minis://` resources, resolved against the **owning session**. The accepted logical mounts are that session's `workspace`, `attachments`, `browser`, and `offloads` trees. Other roots (including `shared`, `memory`, arbitrary absolute paths and URLs) are not accepted as image inputs.
- The supplied session identifier is validated and is used to resolve the session-private host location. The resolver rejects traversal, symbolic links, foreign-session resolution and non-regular/unreadable input files. Evidence files are rechecked around reads/decodes to reduce path substitution races.
- Local crop/diff do not upload image bytes, invoke a model, or use the Vision Group. Their generated PNG/JSON artifacts stay under the owning session's `workspace/vision-artifacts` directory.
- The evidence operations **do transmit image data and the question to the selected/configured provider**. Long screenshots may be sent as multiple resized region images. Do not use these operations for material that must remain on-device. Provider retention, processing, billing and network transport are controlled by that provider and its configuration, not by this local cache.
- No network/model request is made merely by compiling or running either JVM suite. The evidence tool can reuse only a complete validated success from its process-local cache; otherwise it calls the configured provider.

## Bounded resource policy

Limits below are intentional input/output guards, not guarantees of availability or quality. Check the implementation if changing them; update tests and this document in the same change.

### Local crop and pixel diff

- Compressed input: at most 16 MiB per image.
- Decoded raster: edge at most 8,192 pixels and at most 4,000,000 pixels total.
- Crop zoom: finite `0.125..8`; the output is rounded to whole pixels and is checked again against raster limits. Crop coordinates refer to the stored raster, not EXIF-rotated/display coordinates.
- Pixel diff requires equal original dimensions and performs no resize. A pixel is changed when the maximum absolute 8-bit alpha/R/G/B channel delta is **greater than** the selected threshold. The optional grid has 1–16 divisions per axis and reports at most 32 changed regions.
- Each output image is limited to 20 MiB; metadata JSON is limited to 64 KiB. The per-session artifact directory is bounded to 254 existing entries and approximately 128 MiB, reserving capacity for a maximum-sized operation. Artifacts are not automatically deduplicated; users may remove old files to free quota.
- Local image operations are serialized and have a 30-second deadline/checkpoint policy. Cancellation, decode failures and resource exhaustion can fail the operation; inputs should be reduced when limits are exceeded.

### Model-assisted evidence

- Input file at most 16 MiB; argument JSON at most 16 KiB.
- A decoded/encoded model region is constrained to at most 1,000,000 pixels and at most 2,048 pixels on either edge. The source is region-decoded; the original full-resolution bitmap is not intentionally decoded as a whole for evidence requests.
- A long screenshot uses target vertical tiles up to 1,200 pixels high with 96-pixel overlap, and at most four leading regions. If further regions would be needed, output identifies that coverage is partial; it does not claim to have read the remainder.
- The total operation deadline is 120 seconds. Operations are serialized; if busy, callers should retry later rather than queue unbounded work.
- Structured result size is at most 128 KiB. Each region reports its own success/failure. The long-OCR path preserves separate overlapping outputs and does not merge or deduplicate repeated text.
- Evidence cache is process-local, session-scoped, LRU, capped at 64 entries and 2 MiB, with a five-minute TTL. Its key is a SHA-256 digest incorporating session, image-content digest, question, tool, path/options and configured backend fingerprint. Only complete validated successes with unchanged configuration are inserted; partial/failure results are not. The cache is volatile and is not a durable record. It must not be treated as cross-session sharing or as a reason to omit provider-privacy review.

## Coordinates and image interpretation

Crop and diff use integer pixel coordinates in the original stored raster. JSON crop metadata gives edge and pixel-center mapping based on the actual rounded output dimensions. Evidence tool boxes are accepted only when finite, ordered, non-empty and within the coordinates of the image supplied to the model; normalized boxes must explicitly declare normalized space. They are then mapped to the corresponding original-raster region edges. **EXIF orientation is not applied**, so coordinates can differ from a gallery or UI's visually rotated image. Model-generated boxes are approximate and must be checked against the original image before any sensitive or irreversible action.

Pixel diff is exact only relative to the decoded 8-bit raster samples and chosen threshold; color management, alpha, image encoders and differing capture conditions can affect results. It does not establish that two interfaces are functionally equivalent. Model-assisted OCR/grounding can miss, hallucinate, reorder, or misread content. Long-OCR chunks overlap by design and may repeat lines; consumers must use the per-region status and coverage flags rather than assume a complete, de-duplicated transcript.

## Validation

### Standalone pure-helper JVM suite

Run from the repository root:

```sh
python3 scripts/test-vision-jvm.py
```

The runner finds a **working JDK 17**, pins Java execution and `JAVA_HOME`/`PATH` to that same installation (useful where the default Java binary cannot start), downloads checksum-pinned Kotlin compiler/JUnit dependencies into ignored `build/vision-jvm/dependencies/`, compiles the actual production `VisionImageCore.kt`, `VisionEvidenceCore.kt`, and `VisionPathScope.kt` alongside actual JVM tests, then runs JUnit. It saves compiler output, JUnit output and a scope manifest under `build/vision-jvm/`.

This suite checks deterministic geometry/diff, bounds, private-session path scope, symlink/traversal defense, evidence tile planning, coordinate mapping, cache identity/TTL/size/eviction and other pure-helper contracts. It is intentionally **not** a full Android build: it does not compile `Bitmap`/`BitmapRegionDecoder` adapters or tool dispatch, does not use Android or PRoot stubs, and cannot establish provider behavior, device decode fidelity, instrumentation behavior, or network security. Dependencies require network access the first time; later runs reuse the local checksum-verified cache.

### Android host compile and focused tests

The manual-only workflow [`.github/workflows/vision.yml`](../.github/workflows/vision.yml) always runs the pure-helper suite. Its `host_compile` input defaults to true and additionally builds the real rclone/Tailscale gomobile AAR when not cached, installs the Android SDK/NDK, compiles the complete `githubDebug` Kotlin source set, and runs focused unit tests for the vision package/tools plus tool-registration/order/vision-modality contracts. It does not assemble/package an APK, sign, install or run instrumentation tests. The separate instrumentation test source is not executed by this host-only workflow.

The workflow is only `workflow_dispatch`; it does not run on push or pull request. Its compile job uses actual Android/Go build dependencies and does not replace them with test stubs. Gradle reports are uploaded even on failure. A green compile verifies Kotlin compilation for that configuration, not runtime correctness on a device or successful upstream model calls.

The pure-helper JVM tests do not execute `VisionGroupResolver.describe` against a mocked repository, so candidate fallback/cancellation behavior in the full resolver is not independently proven by that standalone suite. Focused Android unit tests compile/exercise neighboring contracts, but provider calls remain intentionally offline and untested.

## Attribution and reuse notes

The implementation here is a native Android/Kotlin design: deterministic image operations stay local, while explicit evidence requests route only through the existing configured Vision Group. No DSH-host component or code from `dsh-vision-router` is ported into the Android app. `ysr666/dsh-vision-router` is a possible **ideas/reference** credit only, not a source-code dependency. Before reusing any implementation from that project, independently verify its current MIT license and file-level notices, preserve required notices/attribution, review the exact files and provenance, and perform the project's usual license review. This note is not a claim that the current toolkit is derived from that code.
