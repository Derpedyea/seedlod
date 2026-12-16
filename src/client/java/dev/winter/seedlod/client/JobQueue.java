package dev.winter.seedlod.client;

import dev.winter.seedlod.client.NativeTerrain.Node;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import org.jspecify.annotations.Nullable;

/**
 * Min-heap of nodes for the workers, lowest cost first. Costs depend on the camera, so a move or
 * turn marks them stale and the next poll recomputes them all at once instead of on every frame.
 */
final class JobQueue {
	private final ToDoubleFunction<Node> cost;
	private final ReentrantLock lock = new ReentrantLock();
	private final Condition available = this.lock.newCondition();
	private Node[] nodes = new Node[256];
	private double[] costs = new double[256];
	private int size;
	private boolean stale;

	JobQueue(ToDoubleFunction<Node> cost) {
		this.cost = cost;
	}

	void add(Node node) {
		this.lock.lock();
		try {
			if (this.size == this.nodes.length) {
				this.nodes = Arrays.copyOf(this.nodes, this.size * 2);
				this.costs = Arrays.copyOf(this.costs, this.size * 2);
			}
			int at = this.size++;
			this.nodes[at] = node;
			this.costs[at] = this.cost.applyAsDouble(node);
			up(at);
			this.available.signal();
		} finally {
			this.lock.unlock();
		}
	}

	/** The camera moved or turned. Recompute costs before the next job is taken. */
	void reprioritize() {
		this.lock.lock();
		try {
			this.stale = true;
		} finally {
			this.lock.unlock();
		}
	}

	@Nullable Node poll(long timeout, TimeUnit unit) throws InterruptedException {
		long nanos = unit.toNanos(timeout);
		this.lock.lockInterruptibly();
		try {
			while (this.size == 0) {
				if (nanos <= 0) return null;
				nanos = this.available.awaitNanos(nanos);
			}
			return pop();
		} finally {
			this.lock.unlock();
		}
	}

	Node take() throws InterruptedException {
		this.lock.lockInterruptibly();
		try {
			while (this.size == 0) this.available.await();
			return pop();
		} finally {
			this.lock.unlock();
		}
	}

	void removeIf(Predicate<Node> filter) {
		this.lock.lock();
		try {
			int kept = 0;
			for (int i = 0; i < this.size; i++) {
				if (filter.test(this.nodes[i])) continue;
				this.nodes[kept] = this.nodes[i];
				this.costs[kept++] = this.costs[i];
			}
			Arrays.fill(this.nodes, kept, this.size, null);
			this.size = kept;
			heapify();
		} finally {
			this.lock.unlock();
		}
	}

	int size() {
		this.lock.lock();
		try {
			return this.size;
		} finally {
			this.lock.unlock();
		}
	}

	void clear() {
		this.lock.lock();
		try {
			Arrays.fill(this.nodes, 0, this.size, null);
			this.size = 0;
		} finally {
			this.lock.unlock();
		}
	}

	private Node pop() {
		if (this.stale) {
			this.stale = false;
			for (int i = 0; i < this.size; i++) this.costs[i] = this.cost.applyAsDouble(this.nodes[i]);
			heapify();
		}
		Node first = this.nodes[0];
		int last = --this.size;
		this.nodes[0] = this.nodes[last];
		this.costs[0] = this.costs[last];
		this.nodes[last] = null;
		if (last > 0) down(0);
		return first;
	}

	private void heapify() {
		for (int i = (this.size >> 1) - 1; i >= 0; i--) down(i);
	}

	private void up(int at) {
		while (at > 0) {
			int parent = (at - 1) >> 1;
			if (this.costs[parent] <= this.costs[at]) return;
			swap(at, parent);
			at = parent;
		}
	}

	private void down(int at) {
		while (true) {
			int child = 2 * at + 1;
			if (child >= this.size) return;
			if (child + 1 < this.size && this.costs[child + 1] < this.costs[child]) child++;
			if (this.costs[at] <= this.costs[child]) return;
			swap(at, child);
			at = child;
		}
	}

	private void swap(int a, int b) {
		Node node = this.nodes[a];
		this.nodes[a] = this.nodes[b];
		this.nodes[b] = node;
		double cost = this.costs[a];
		this.costs[a] = this.costs[b];
		this.costs[b] = cost;
	}
}
