package io.github.jesperandersson89.vesta

class InMemoryClientEventStoreTests : ClientEventStoreContract() {
    override fun createStore(): ClientEventStore = InMemoryClientEventStore()
}
