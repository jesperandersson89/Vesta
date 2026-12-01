package io.github.jesperandersson89.vesta

import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SqliteClientEventStoreTests : ClientEventStoreContract() {
    override fun createStore(): ClientEventStore = SqliteClientEventStore(ApplicationProvider.getApplicationContext(), name = null)
}
