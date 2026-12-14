package dev.winter.seedlod.gen;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.util.Locale;
import java.util.Objects;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Optional four-lane kernel for launchers which don't resolve the Vector API. */
final class NativeRows {
	static final MethodHandle SPAN = open();

	private static MethodHandle open() {
		String arch = switch (System.getProperty("os.arch", "").toLowerCase(Locale.ROOT)) {
			case "amd64", "x86_64" -> "x86_64";
			case "aarch64", "arm64" -> "aarch64";
			default -> null;
		};
		String os = System.getProperty("os.name", "");
		if (arch == null) return null;
		String name;
		if (os.startsWith("Mac")) name = "macos-" + arch + ".dylib";
		else if (os.startsWith("Linux")) name = "linux-" + arch + ".so";
		else if (os.startsWith("Windows")) name = "windows-" + arch + ".dll";
		else return null;

		try (var resource = NativeRows.class.getResourceAsStream("/dev/winter/seedlod/natives/perlin-" + name)) {
			if (resource == null) return null;
			var file = Files.createTempFile("seedlod-", "-" + name);
			try {
				Files.write(file, resource.readAllBytes());
				var library = SymbolLookup.libraryLookup(file, Arena.global());
				return Linker.nativeLinker().downcallHandle(library.find("seedlod_span").orElseThrow(),
					FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS, ADDRESS,
						JAVA_INT, JAVA_INT, JAVA_INT, JAVA_FLOAT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT),
					Linker.Option.critical(true));
			} finally {
				try { Files.deleteIfExists(file); }
				catch (IOException locked) { file.toFile().deleteOnExit(); }
			}
		} catch (IOException | LinkageError | RuntimeException unavailable) {
			System.getLogger("seedlod").log(System.Logger.Level.WARNING, "Cannot load SIMD kernel " + name, unavailable);
			return null;
		}
	}

	// The downcall borrows heap arrays for at most 128 samples. Never retain a pointer in C.
	static int add(float[] out, int start, int length, float[] dx, float[] dz, int offset, float amp,
			float[] cx, float[] cy, float[] cz, int k00, int k10, int k01, int k11) {
		int n = length & ~3;
		Objects.checkFromIndexSize(start, n, out.length);
		Objects.checkFromIndexSize(offset, n, Math.min(dx.length, dz.length));
		// Each gradient index consists of two masked four-bit values from PerlinRows.span.
		if (((k00 | k10 | k01 | k11) & ~255) != 0 || cx.length < 256 || cy.length < 256 || cz.length < 256) {
			throw new IndexOutOfBoundsException("Invalid Perlin gradient");
		}
		try {
			SPAN.invokeExact(MemorySegment.ofArray(out), MemorySegment.ofArray(dx), MemorySegment.ofArray(dz),
				MemorySegment.ofArray(cx), MemorySegment.ofArray(cy), MemorySegment.ofArray(cz),
				start, offset, n, amp, k00, k10, k01, k11);
			return n;
		} catch (Throwable failure) {
			throw new IllegalStateException("Seed LOD SIMD downcall failed", failure);
		}
	}
}
