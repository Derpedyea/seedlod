package dev.winter.seedlod.gen;

import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorSpecies;

/** Loaded only with the Vector API resolved. No native libraries or CPU-specific instruction set required. */
final class VectorRows {
	private static final VectorSpecies<Float> SPECIES = FloatVector.SPECIES_PREFERRED;

	static int lanes() { return SPECIES.length(); }

	private static FloatVector fade(FloatVector t) {
		return t.mul(t).mul(t).mul(t.mul(t.mul(6f).sub(15f)).add(10f));
	}

	// Keep the exact scalar multiply/add order. FMA would change terrain at density thresholds.
	static int add(float[] out, int start, int length, float[] dx, float[] dz, int offset, float amp,
			float[] cx, float[] cy, float[] cz, int k00, int k10, int k01, int k11) {
		var x00 = FloatVector.broadcast(SPECIES, cx[k00]);
		var x10 = FloatVector.broadcast(SPECIES, cx[k10]);
		var x01 = FloatVector.broadcast(SPECIES, cx[k01]);
		var x11 = FloatVector.broadcast(SPECIES, cx[k11]);
		var z00 = FloatVector.broadcast(SPECIES, cz[k00]);
		var z10 = FloatVector.broadcast(SPECIES, cz[k10]);
		var z01 = FloatVector.broadcast(SPECIES, cz[k01]);
		var z11 = FloatVector.broadcast(SPECIES, cz[k11]);
		var y00 = FloatVector.broadcast(SPECIES, cy[k00]);
		var y10 = FloatVector.broadcast(SPECIES, cy[k10]);
		var y01 = FloatVector.broadcast(SPECIES, cy[k01]);
		var y11 = FloatVector.broadcast(SPECIES, cy[k11]);
		int end = SPECIES.loopBound(length);
		for (int i = 0; i < end; i += SPECIES.length()) {
			var x = FloatVector.fromArray(SPECIES, dx, offset + i);
			var z = FloatVector.fromArray(SPECIES, dz, offset + i);
			var x1 = x.sub(1f);
			var z1 = z.sub(1f);
			var a = x.mul(x00).add(z.mul(z00)).add(y00);
			var b = x1.mul(x10).add(z.mul(z10)).add(y10);
			var c = x.mul(x01).add(z1.mul(z01)).add(y01);
			var d = x1.mul(x11).add(z1.mul(z11)).add(y11);
			var fx = fade(x);
			var lo = a.add(fx.mul(b.sub(a)));
			var hi = c.add(fx.mul(d.sub(c)));
			var value = lo.add(fade(z).mul(hi.sub(lo)));
			FloatVector.fromArray(SPECIES, out, start + i).add(value.mul(amp)).intoArray(out, start + i);
		}
		return end;
	}
}
