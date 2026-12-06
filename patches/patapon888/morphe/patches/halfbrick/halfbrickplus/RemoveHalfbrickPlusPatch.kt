package patapon888.morphe.patches.halfbrick.halfbrickplus

import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.resourcePatch
import patapon888.morphe.patches.fruitninja.native.RETURN_FALSE
import patapon888.morphe.patches.fruitninja.native.RETURN_TRUE
import patapon888.morphe.patches.fruitninja.native.arm64OnlyPatch
import patapon888.morphe.patches.halfbrick.il2cpp.findIl2CppMethods
import java.io.RandomAccessFile

private const val LIBRARY = "lib/arm64-v8a/libil2cpp.so"
private const val METADATA = "assets/bin/Data/Managed/Metadata/global-metadata.dat"

// Methods of Halfbrick's Unity package (com.halfbrick.halfbrickplus) and what they now return.
private val METHODS = mapOf(
    "Subscription" to mapOf("IsGamePurchased" to RETURN_TRUE),
    "halfbrickPlusSystem" to mapOf(
        "IsGamePurchased" to RETURN_TRUE,
        "CanPlayTheGame" to RETURN_TRUE,
        "OnPlacement" to RETURN_FALSE, // no Halfbrick+ placement (paywall) is shown
    ),
)

/**
 * Halfbrick's Unity games (Fruit Ninja Classic, Mega Jump, ...) ask for a Halfbrick+ subscription
 * check, which needs the network. The game is treated as owned, so the pop-up never blocks it.
 *
 * The methods are found by name in the game's IL2CPP metadata, so the patch works on any version of
 * any game using the package. A game without them is not a Halfbrick+ game and is left alone.
 */
@Suppress("unused")
val removeHalfbrickPlusPatch = resourcePatch(
    name = "Remove Halfbrick+ check",
    description = "Removes the Halfbrick+ subscription pop-up that blocks the game, so it can be played offline. " +
        "Works on Halfbrick's Unity games with Halfbrick+. Only the arm64-v8a library is kept.",
    default = false,
) {
    dependsOn(arm64OnlyPatch)

    execute {
        val library = get(LIBRARY)
        val metadata = get(METADATA)
        if (!library.isFile || !metadata.isFile) throw PatchException(
            "Not a Halfbrick+ Unity game: $LIBRARY or $METADATA not found. " +
                "For a Unity game, patch the full app (base and splits)."
        )

        val found = findIl2CppMethods(library, metadata, METHODS.mapValues { it.value.keys })
            .filter { it.image == "halfbrickPlus.dll" }
        val missing = METHODS.flatMap { (type, methods) -> methods.keys.map { "$type.$it" } } -
            found.map { "${it.type}.${it.name}" }.toSet()
        if (found.isEmpty()) throw PatchException("Not a Halfbrick+ game: the game has no halfbrickPlus.dll code.")
        if (missing.isNotEmpty()) throw PatchException(
            "Unsupported Halfbrick+ version: ${missing.joinToString()} not found in halfbrickPlus.dll."
        )
        // A method name appearing twice (an overload) would make the patch ambiguous.
        found.groupBy { "${it.type}.${it.name}" }.filterValues { it.size > 1 }.keys.takeIf { it.isNotEmpty() }?.let {
            throw PatchException("Unexpected overloads: ${it.joinToString()}. Unsupported game version?")
        }

        RandomAccessFile(library, "rw").use { file ->
            found.forEach { method ->
                file.seek(method.fileOffset)
                file.write(hex(METHODS.getValue(method.type).getValue(method.name)))
            }
        }
    }
}

private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
