package org.oms.signer.i18n

import android.content.res.Resources

/** Process-local display resources. Rebind on activity creation without retaining the activity. */
internal object CardText {
    @Volatile
    private lateinit var resources: UiMessageResources

    fun bind(source: UiMessageResources) {
        resources = source
    }

    fun bind(source: Resources) = bind(object : UiMessageResources {
        override fun getString(resourceId: Int, arguments: Array<out Any>): String =
            if (arguments.isEmpty()) source.getString(resourceId) else source.getString(resourceId, *arguments)

        override fun getPlural(resourceId: Int, quantity: Int, arguments: Array<out Any>): String =
            source.getQuantityString(resourceId, quantity, *arguments)
    })

    // Callers supply public labels, protocol identifiers and counts only.
    private fun publicArguments(args: Array<out Any>) = args.map {
        when (it) {
            is String -> UiMessageArgument.PublicText(it)
            is Int -> UiMessageArgument.PublicInt(it)
            is Long -> UiMessageArgument.PublicLong(it)
            is UByte -> UiMessageArgument.PublicInt(it.toInt())
            is UShort -> UiMessageArgument.PublicInt(it.toInt())
            is UInt -> UiMessageArgument.PublicLong(it.toLong())
            else -> error("Unsupported public message argument")
        }
    }

    fun get(id: Int, vararg args: Any): String =
        UiMessages.resolve(UiMessage.Text(id, publicArguments(args)), resources)

    fun quantity(id: Int, count: Int, vararg args: Any): String =
        UiMessages.resolve(UiMessage.Plural(id, count, publicArguments(args)), resources)
}
