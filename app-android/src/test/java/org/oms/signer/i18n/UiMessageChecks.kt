package org.oms.signer.i18n

fun checkUiMessages() {
    val resources = RecordingUiMessageResources()
    val formatted = UiMessage.Text(
        resourceId = 101,
        arguments = listOf(
            UiMessageArgument.PublicInt(2),
            UiMessageArgument.PublicText("Satochip"),
            UiMessageArgument.PublicLong(42L),
        ),
    )

    check(UiMessages.resolve(formatted, resources) == "string:101")
    check(resources.lastStringId == 101)
    check(resources.lastArguments.contentEquals(arrayOf<Any>(2, "Satochip", 42L)))

    val plural = UiMessage.Plural(
        resourceId = 202,
        quantity = 3,
        arguments = listOf(UiMessageArgument.PublicInt(3)),
    )
    check(UiMessages.resolve(plural, resources) == "plural:202:3")
    check(resources.lastPluralId == 202)
    check(resources.lastQuantity == 3)
    check(resources.lastPluralArguments.contentEquals(arrayOf(3)))

    check(UiMessages.resolve(UiMessage.Text(303), resources) == "string:303")
    check(resources.lastArguments.isEmpty())

    check(runCatching { UiMessage.Plural(resourceId = 1, quantity = -1) }.isFailure)
}

private class RecordingUiMessageResources : UiMessageResources {
    var lastStringId: Int? = null
    var lastArguments: Array<out Any> = emptyArray()
    var lastPluralId: Int? = null
    var lastQuantity: Int? = null
    var lastPluralArguments: Array<out Any> = emptyArray()

    override fun getString(resourceId: Int, arguments: Array<out Any>): String {
        lastStringId = resourceId
        lastArguments = arguments
        return "string:$resourceId"
    }

    override fun getPlural(resourceId: Int, quantity: Int, arguments: Array<out Any>): String {
        lastPluralId = resourceId
        lastQuantity = quantity
        lastPluralArguments = arguments
        return "plural:$resourceId:$quantity"
    }
}
