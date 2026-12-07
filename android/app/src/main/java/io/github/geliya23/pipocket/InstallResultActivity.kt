package io.github.geliya23.pipocket

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.widget.Toast

class InstallResultActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirmation != null) startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            else Toast.makeText(this, "Android did not provide install confirmation", Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, if (status == PackageInstaller.STATUS_SUCCESS) "Pi Pocket updated" else "Installation cancelled or failed ($status)", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
