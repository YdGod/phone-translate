# Fullcolor comic benchmark corpus

Six complete color pages were selected before OCR:3 Japanese and 3 English. They are test assets only and must not be copied into the production APK. No translation API was called by the collection task.

## Reproducible selection

Seed: `2026-12-04-fullcolor-v046`.

Within each language, candidate IDs are ranked by ascending hexadecimal SHA256 of UTF8(seed + `|` + id); first 3 are selected. The full candidate lists, hashes, initial choice and replacement reason are in `sampling-plan.json`.

The initial Japanese pool was Pepper & Carrot episode 3 pages 1–7 and episode 6 pages 1–9, excluding covers/credits. Initial English sourceTheft! A History of Music was rejected when all 3 selected pages were visually monochrome. The replacement English pool was the first 12 chronological complete 1906 Little Nemo scans listed in the Commons1906category, excluding partial panels and the non-US alternative edition. The seed was retained. No OCR output was inspected when selecting or excluding samples.

This is a small, convenience-source, language-stratified pseudo-random exploratory sample, not a uniform random draw from all online comics. The selected Japanese pages use mostly horizontal Japanese; existing user-provided vertical Japanese manga remains a separate regression set.

## Selected pages

| ID | Source | Size | Useful challenges |
|---|---|---|---|
| ja-pepper-e06-p05 | [Official episode 6](https://www.peppercarrot.com/ja/webcomic/ep06_The-Potion-Contest.html) |1200×1660|Dense dialogue, bold/italic sound effects, white outlined text across colored art|
| ja-pepper-e03-p05 | [Official episode 3](https://www.peppercarrot.com/ja/webcomic/ep03_The-secret-ingredients.html) |1200×1660|Blue/green texture, irregular balloons, plain dialogue control|
| ja-pepper-e03-p06 | [Official episode 3](https://www.peppercarrot.com/ja/webcomic/ep03_The-secret-ingredients.html) |1200×1660|Orange/purple texture, mixed balloon sizes|
| en-nemo-1906-01-21 | [Commons file](https://commons.wikimedia.org/wiki/File:Little_Nemo_1906-01-21.jpg) |1752×2320|Aged scan, small handlettering, colored caption strips, display title|
| en-nemo-1906-01-07 | [Commons file](https://commons.wikimedia.org/wiki/File:Little_Nemo_1906-01-07.jpg) |1764×2311|Color panels, dense tiny captions, historical stylized lettering|
| en-nemo-1906-02-11 | [Commons file](https://commons.wikimedia.org/wiki/File:Little_Nemo_1906-02-11.jpg) |1748×2337|Ornamental backgrounds, serif display title, tiny text on pattern|

## Credits and source terms

Pepper & Carrot: art/story David Revoy; Japanese translation guruguru, with episode-page contributor credits. The [official About page](https://www.peppercarrot.com/en/about/index.html) states CC BY 4.0 for webcomics/translations/artwork unless otherwise noted. Preserve credit and license/source links; mark translations or other derivatives as changes.

Little Nemo in Slumberland: Winsor McCay (1869–1934), original 1906 newspaper pages, scans via Wikimedia Commons with archive.org listed as source. Each selected file page labels the work PD-US. Creator and date are retained; no blanket legal opinion about every jurisdiction is asserted. Historical imagery and language are included only as source material for engineering testing, not endorsement.

The English originals are relatively large scans. Keep the downloaded JPEGs unchanged; any device-side resolution limit/resampling should be reported as part of the tested pipeline rather than silently altering this corpus.

`manifest.json` contains exact URLs, dimensions, bytes, SHA256, features and short manually read ground-truth snippets. The snippets are spot checks, not full transcription or a claimed accuracy score. Rejected monochrome downloads are outside test assets in `.tools/fullcolor-rejected/` solely for provenance.

