package dev.jellyfinvr

import org.junit.Assert.*
import org.junit.Test

class ViewingPresetsTest {
    private class MemoryStorage : PresetStorage {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    }

    @Test fun defaultsAreInsideSafeBoundsAndDistinct() {
        for (slot in PresetSlot.values()) {
            // Clamping a default must not change it.
            assertEquals(slot.name, slot.default, ViewingPreset.of(slot.default.applyTo(ScreenLayout())))
        }
        assertEquals(4, PresetSlot.values().map { it.default }.toSet().size)
        assertTrue(PresetSlot.CINEMA.default.distance > PresetSlot.COUCH.default.distance)
        assertTrue(PresetSlot.BED.default.elevation > PresetSlot.COUCH.default.elevation)
    }

    @Test fun saveThenLoadRoundTripsAcrossRestarts() {
        val storage = MemoryStorage()
        PresetBank(storage).save(PresetSlot.DESK, ScreenLayout(size = 0.7f, distance = 2.75f, elevation = 15f, subtitleOffset = 0.9f))
        val reopened = PresetBank(storage)
        assertEquals(ViewingPreset(0.7f, 2.75f, 15f, 0.9f), reopened.load(PresetSlot.DESK))
        assertTrue(reopened.isCustom(PresetSlot.DESK))
        assertFalse(reopened.isCustom(PresetSlot.COUCH))
        assertEquals(PresetSlot.COUCH.default, reopened.load(PresetSlot.COUCH))
    }

    @Test fun slotsAreIndependent() {
        val bank = PresetBank(MemoryStorage())
        bank.save(PresetSlot.BED, ScreenLayout(size = 1.4f, elevation = 90f))
        assertEquals(PresetSlot.COUCH.default, bank.load(PresetSlot.COUCH))
        assertEquals(PresetSlot.DESK.default, bank.load(PresetSlot.DESK))
        assertEquals(90f, bank.load(PresetSlot.BED).elevation, 0f)
    }

    @Test fun savingIgnoresPerTitleAspect() {
        val bank = PresetBank(MemoryStorage())
        bank.save(PresetSlot.COUCH, ScreenLayout(aspect = 2.39f, size = 1.2f))
        val applied = bank.load(PresetSlot.COUCH).applyTo(ScreenLayout(aspect = 4f / 3f))
        assertEquals(4f / 3f, applied.aspect, 0f)
        assertEquals(1.2f, applied.size, 0f)
    }

    @Test fun savingUnsafeLayoutsStoresClampedValues() {
        val bank = PresetBank(MemoryStorage())
        bank.save(PresetSlot.BED, ScreenLayout(size = 9f, distance = 0.1f, elevation = 300f, subtitleOffset = 50f))
        val loaded = bank.load(PresetSlot.BED)
        assertEquals(ScreenLayout.MAX_SIZE, loaded.size, 0f)
        assertEquals(ScreenLayout.MIN_DISTANCE, loaded.distance, 0f)
        assertEquals(ScreenLayout.MAX_ELEVATION, loaded.elevation, 0f)
        assertEquals(loaded, ViewingPreset.decode(loaded.encode()))
    }

    @Test fun corruptStorageFallsBackToDefaults() {
        val storage = MemoryStorage()
        val bank = PresetBank(storage)
        for (bad in listOf("", "garbage", "1|1|2|3", "2|1|3|0|0.4", "1|a|3|0|0.4", "1|NaN|3|0|0.4", "1|1|Infinity|0|0.4", "1|1|3|0|0.4|9")) {
            storage.put(PresetSlot.COUCH.key, bad)
            assertEquals(bad, PresetSlot.COUCH.default, bank.load(PresetSlot.COUCH))
            assertFalse(bad, bank.isCustom(PresetSlot.COUCH))
        }
    }

    @Test fun outOfRangeStoredValuesAreClampedNotTrusted() {
        val storage = MemoryStorage()
        storage.put(PresetSlot.DESK.key, "1|50|0|-20|500")
        val loaded = PresetBank(storage).load(PresetSlot.DESK)
        assertEquals(ScreenLayout.MAX_SIZE, loaded.size, 0f)
        assertEquals(ScreenLayout.MIN_DISTANCE, loaded.distance, 0f)
        assertEquals(0f, loaded.elevation, 0f)
        assertTrue(loaded.subtitleOffset <= loaded.distance - 1f)
    }

    @Test fun resetRestoresEveryDefault() {
        val bank = PresetBank(MemoryStorage())
        for (slot in PresetSlot.values()) bank.save(slot, ScreenLayout(size = 1.5f, distance = 5f, elevation = 15f))
        assertTrue(PresetSlot.values().all(bank::isCustom))
        bank.resetAll()
        for (slot in PresetSlot.values()) assertEquals(slot.default, bank.load(slot))
    }
}
