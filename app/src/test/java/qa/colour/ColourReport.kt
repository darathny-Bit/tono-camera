package qa.colour

import java.io.File

/** Writes build/reports/colour/colour-report.md and .json so CI can show and keep the results. */
object ColourReport {
    val dir: File = File(System.getProperty("user.dir"), "build/reports/colour").apply { mkdirs() }

    fun write(results: List<LookResult>, perf: Map<String, Double>, paths: Map<String, Double> = emptyMap()) {
        val md = StringBuilder("# Colour accuracy report\n\n")
        md.append("| Look | Result | ΔE to target (mean) | Max ΔE | Change vs Natural | Saturation | Skin sat. | Skin hue | Grey warmth b* | Shadows darker by | White L* |\n")
        md.append("|---|---|---|---|---|---|---|---|---|---|---|\n")
        for (r in results) {
            val m = r.metrics
            md.append("| ${r.spec.name} | ${if (r.passed) "✅ pass" else "❌ fail"} | %.2f | %.2f | %.2f | x%.2f | x%.2f | %.1f° | %+.2f | %.1f | %.1f |\n".format(
                m["meanDeltaE"], m["maxDeltaE"], m["deltaEFromNatural"], m["saturationGain"], m["skinSaturationGainMax"],
                m["skinHueShiftMax"], m["neutralWarmthB"], m["blackDrop"], m["whiteL"]))
        }
        for (r in results.filter { !it.passed }) {
            md.append("\n**${r.spec.name} failures**\n\n")
            r.failures.forEach { md.append("- $it\n") }
        }
        if (paths.isNotEmpty()) {
            md.append("\n## Viewfinder and saved photo match the look (ΔE, under 1 is invisible)\n\n")
            paths.forEach { (k, v) -> md.append("- $k: %.2f\n".format(v)) }
        }
        if (perf.isNotEmpty()) {
            md.append("\n## Colour pipeline speed (JVM, CPU path)\n\n")
            perf.forEach { (k, v) -> md.append("- $k: %.1f ms per megapixel\n".format(v)) }
        }
        for (r in results) {
            md.append("\n<details><summary>${r.spec.name}: per-patch Delta E</summary>\n\n| Patch | ΔE to target | Sat. | Hue shift | Hue off target | L* off target |\n|---|---|---|---|---|---|\n")
            r.patches.sortedByDescending { it.deltaE }.forEach {
                md.append("| ${it.patch.name} | %.2f | x%.2f | %+.1f° | %+.1f° | %+.1f |\n".format(it.deltaE, it.chromaGain, it.hueShift, it.hueDrift, it.out.l - it.target.l))
            }
            md.append("\n</details>\n")
        }
        File(dir, "colour-report.md").writeText(md.toString())

        val json = results.joinToString(",\n", "{\n\"looks\": [\n", "\n],\n") { r ->
            val metrics = r.metrics.entries.joinToString(", ") { "\"${it.key}\": %.4f".format(it.value) }
            val fails = r.failures.joinToString(", ") { "\"" + it.replace("\"", "'") + "\"" }
            "{\"name\": \"${r.spec.name}\", \"passed\": ${r.passed}, \"metrics\": {$metrics}, \"failures\": [$fails]}"
        } + "\"pipelineMsPerMegapixel\": {" + perf.entries.joinToString(", ") { "\"${it.key}\": %.2f".format(it.value) } + "}\n}\n"
        File(dir, "colour-report.json").writeText(json)
    }
}
