package dev.winter.seedlod.client;

/** Corner order is local (u,v) = 00, 10, 01, 11, independent of the face winding. */
final class SurfaceAo {
	private static final int SIDE = SurfaceMesh.SIDE;
	private final int[] ground = new int[SurfaceMesh.CELLS];
	private final int[] bases;
	private final int[] crowns;

	SurfaceAo(int[] bases, int[] crowns) {
		this.bases = bases;
		this.crowns = crowns;
	}

	void set(int i, int top) { ground[i] = top; }

	// Water has no solid height. A raised canopy occludes other crowns but
	// leaves light in the gap above the ground.
	private int blocks(int i, int h) {
		return ground[i] > h || crowns[i] > h && bases[i] <= h ? 1 : 0;
	}

	static int corner(int a, int b, int diagonal) {
		return a + b == 2 ? 3 : a + b + diagonal;
	}

	int top(int i, int h) {
		boolean west = i % SIDE != 0, east = i % SIDE != SIDE - 1;
		boolean north = i >= SIDE, south = i < ground.length - SIDE;
		int w = west ? blocks(i - 1, h) : 0;
		int e = east ? blocks(i + 1, h) : 0;
		int n = north ? blocks(i - SIDE, h) : 0;
		int s = south ? blocks(i + SIDE, h) : 0;
		return corner(w, n, west && north ? blocks(i - SIDE - 1, h) : 0)
			| corner(e, n, east && north ? blocks(i - SIDE + 1, h) : 0) << 2
			| corner(w, s, west && south ? blocks(i + SIDE - 1, h) : 0) << 4
			| corner(e, s, east && south ? blocks(i + SIDE + 1, h) : 0) << 6;
	}

	// A wall samples the column just outside it and its two tangential
	// neighbours. Only the actual contact edge gets a floor shadow.
	int wall(int front, int side, int top, int bottom) {
		if (front < 0) return 0; // transition skirt
		int stride = side <= 2 ? SIDE : 1;
		int axis = side <= 2 ? front / SIDE : front % SIDE;
		int foot = ground[front] == bottom ? 1 : 0;
		int a = axis == 0 ? 0 : ground[front - stride];
		int b = axis == SIDE - 1 ? 0 : ground[front + stride];
		return (a >= top ? 1 : 0) | (b >= top ? 1 : 0) << 2
			| corner(a > bottom ? 1 : 0, foot, a >= bottom ? 1 : 0) << 4
			| corner(b > bottom ? 1 : 0, foot, b >= bottom ? 1 : 0) << 6;
	}
}
