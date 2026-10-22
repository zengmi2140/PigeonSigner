package org.oms.signer

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.oms.signer.bindings.bindingVersion

class BindingInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(bindingVersion() == "0.1.0") { "native API version mismatch" }
            result.putString("result", "PASS: native binding version 0.1.0")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("result", "FAIL: " + failure.javaClass.simpleName)
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
