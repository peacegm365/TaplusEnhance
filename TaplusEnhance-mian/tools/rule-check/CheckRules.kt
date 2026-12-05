package com.taplus.enhance.copydirect

import java.io.File

private fun read(file: File) = file.inputStream().use(RuleFormat::readText)

private fun load(root: File, strict: Boolean): Map<String, Pair<File, RuleFormat.Entry>> {
    val rules = linkedMapOf<String, Pair<File, RuleFormat.Entry>>()
    // The original layout is needed only for the baseline of the migration PR.
    val v1 = root.resolve("v1")
    val files = if (v1.isDirectory) v1.walkTopDown() else root.listFiles().orEmpty().asSequence()
    for (file in files.filter { it.isFile && it.extension.equals("json", ignoreCase = true) }) {
        val entry = try {
            if (strict) RuleFormat.decodeRepository(read(file)) else RuleFormat.decode(read(file)).single()
        } catch (e: Exception) {
            error("${file.relativeTo(root)}: ${e.message}")
        }
        val previous = rules.put(entry.id, file to entry)
        check(previous == null) { "重复 UUID ${entry.id}：${previous?.first?.relativeTo(root)}、${file.relativeTo(root)}" }
    }
    return rules
}

private fun regression(fixtures: File) {
    fun target(rule: RuleFormat.Entry, text: String): String? {
        val trigger = Regex(rule.trigger)
        val match = trigger.find(text) ?: return null
        val link = RuleTemplate.matchingUrl(webUrls(text), listOf(trigger))
        return RuleTemplate.expander(text, match.value, link, listOfNotNull(rule.extract.takeIf(String::isNotBlank)?.let(::Regex)),
            rule.extract.isNotBlank(), false, emptyList())?.invoke(rule.template, true)
    }
    val legacyText = read(fixtures.resolve("legacy-export.fixture"))
    val legacy = RuleFormat.decode(legacyText).single()
    check(legacy.switchTitle == "" && legacy.versionName == "1.0-beta" && legacy.version == 0)
    check(legacy.pageId == "旧版测试页" && legacy.desc == "旧说明")
    check(RuleFormat.decode(RuleFormat.encode(listOf(legacy))).single() == legacy)
    check(runCatching { RuleFormat.validateWrite(legacy) }.isFailure)
    check(RuleFormat.validateWrite(legacy.copy(switchTitle = "测试")).versionName == "1.0-beta")
    check(target(legacy, "订单：AB 123") == "https://example.com/order/AB%20123")
    check(target(legacy, "不是订单") == null)
    val web = RuleFormat.decode(read(fixtures.resolve("old-web-export.fixture"))).single()
    check(target(web, "说明 https://example.com/help 分享 https://pan.quark.cn/s/example") == "https://pan.quark.cn/s/example")
    check(RuleFormat.newer(web, web.copy(version = 0)) === web)
    check(RuleFormat.newer(web, web.copy(name = "同版本修改")) === web)
    val update = web.copy(version = 2)
    check(RuleFormat.newer(web, update) === update)
    check(runCatching { RuleFormat.decodeRepository(legacyText + " trailing") }.isFailure)
    check(runCatching { RuleFormat.decodeRepository(RuleFormat.encode(listOf(web)).replace("\"version\": 1", "\"version\": 1.5")) }.isFailure)
    check(runCatching { RuleFormat.decodeRepository(RuleFormat.encode(listOf(web.copy(template = "https://example.com/\${r1}")))) }.isFailure)
    println("v1 兼容、匹配跳转和版本回归通过")
}

fun main(args: Array<String>) {
    require(args.size == 3) { "用法：check.sh <旧仓库目录> <新仓库目录> <回归样本目录>" }
    regression(File(args[2]))
    val base = load(File(args[0]), strict = false)
    val head = File(args[1])
    check(head.resolve("v1").isDirectory) { "v1 规则必须放在 v1/ 目录" }
    check(head.listFiles().orEmpty().none { it.isFile && it.extension.equals("json", ignoreCase = true) }) {
        "请把仓库根目录的规则移到 v1/"
    }
    val next = load(head, strict = true)
    for ((id, pair) in next) {
        val (file, entry) = pair
        val old = base[id]?.second
        if (entry == old) continue
        check(entry.switchTitle.isNotEmpty()) { "${file.relativeTo(head)}：请填写设置页开关标题" }
        check(old == null || entry.version > old.version) {
            "${file.relativeTo(head)}：修改同一 UUID 的规则必须提高 version（原版本 ${old?.version}）"
        }
    }
    println("投稿检查通过：${next.size} 条规则")
}
