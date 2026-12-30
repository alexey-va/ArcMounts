package ru.arc.mounts

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.Style
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver
import ru.arc.util.TextUtils

/** Stable command feedback owned by the mount plugin rather than the ARC implementation. */
internal object MountText {
    fun noPermissions(): Component =
        Component.text("[", NamedTextColor.GRAY)
            .append(Component.text("!", NamedTextColor.DARK_RED))
            .append(Component.text("] ", NamedTextColor.GRAY))
            .append(Component.text("У вас нет на это разрешения!", NamedTextColor.DARK_RED))
            .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false)

    fun playerOnly(): Component = Component.text("Эта команда доступна только игрокам!", NamedTextColor.RED)

    fun mm(text: String, strip: Boolean = true): Component = TextUtils.mm(text, strip)
}

// The ARC pack translates these keys to "%s". Without it the client uses the readable fallback.
// Only explicit tags in authored templates are controls. Never scan names or commands for key names.
private fun control(name: String, fallback: String, glyph: Char): TagResolver {
    val icon = Component.text(glyph, NamedTextColor.WHITE)
        .font(Style.DEFAULT_FONT)
        .decoration(TextDecoration.ITALIC, false)
        .decoration(TextDecoration.BOLD, false)
    return Placeholder.component(name, Component.translatable("arc.ui.control.$name", fallback, icon))
}

private val mountControls = TagResolver.resolver(
    control("lmb", "ЛКМ", '\uE53B'),
    control("rmb", "ПКМ", '\uE53C'),
    control("shift", "Shift", '\uE53D'),
    control("ctrl", "Ctrl", '\uE5B4'),
    control("space", "Пробел", '\uE5B7'),
)

internal fun mountText(raw: String): Component =
    TextUtils.mm(raw, mountControls).decoration(TextDecoration.ITALIC, false)
