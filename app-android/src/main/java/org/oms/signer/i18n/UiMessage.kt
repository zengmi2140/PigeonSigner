package org.oms.signer.i18n

import android.content.Context

/** A value whose contents are approved for ordinary UI display. Never wrap secrets here. */
sealed interface UiMessageArgument {
    data class PublicText(val value: String) : UiMessageArgument
    data class PublicInt(val value: Int) : UiMessageArgument
    data class PublicLong(val value: Long) : UiMessageArgument
}

/** A resource-backed message that can cross non-Compose state and callback boundaries. */
sealed interface UiMessage {
    val resourceId: Int
    val arguments: List<UiMessageArgument>

    data class Text(
        override val resourceId: Int,
        override val arguments: List<UiMessageArgument> = emptyList(),
    ) : UiMessage

    data class Plural(
        override val resourceId: Int,
        val quantity: Int,
        override val arguments: List<UiMessageArgument> = emptyList(),
    ) : UiMessage {
        init {
            require(quantity >= 0) { "Plural quantity must be non-negative" }
        }
    }
}

/** Resource operations keep formatting testable without Android's mocked JVM resources. */
interface UiMessageResources {
    fun getString(resourceId: Int, arguments: Array<out Any>): String

    fun getPlural(resourceId: Int, quantity: Int, arguments: Array<out Any>): String
}

object UiMessages {
    fun resolve(message: UiMessage, resources: UiMessageResources): String {
        val arguments = message.arguments.map(UiMessageArgument::toFormatValue).toTypedArray()
        return when (message) {
            is UiMessage.Text -> resources.getString(message.resourceId, arguments)
            is UiMessage.Plural -> resources.getPlural(message.resourceId, message.quantity, arguments)
        }
    }

    fun resolve(context: Context, message: UiMessage): String =
        resolve(message, ContextUiMessageResources(context))
}

private fun UiMessageArgument.toFormatValue(): Any = when (this) {
    is UiMessageArgument.PublicText -> value
    is UiMessageArgument.PublicInt -> value
    is UiMessageArgument.PublicLong -> value
}

private class ContextUiMessageResources(private val context: Context) : UiMessageResources {
    override fun getString(resourceId: Int, arguments: Array<out Any>): String =
        if (arguments.isEmpty()) context.getString(resourceId) else context.getString(resourceId, *arguments)

    override fun getPlural(resourceId: Int, quantity: Int, arguments: Array<out Any>): String =
        if (arguments.isEmpty()) context.resources.getQuantityString(resourceId, quantity)
        else context.resources.getQuantityString(resourceId, quantity, *arguments)
}
