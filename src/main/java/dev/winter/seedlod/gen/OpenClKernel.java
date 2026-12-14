package dev.winter.seedlod.gen;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * One in-order GPU queue per generation worker. Minecraft ships JNA. The OpenCL driver is optional
 * and loaded only when requested. No GL context, render-thread callbacks or shared Minecraft buffers.
 */
final class OpenClKernel implements AutoCloseable {
	// OpenCL 1.2 ABI on 64-bit JVMs (size_t and cl_bitfield are both 64 bits, including on Windows).
	private interface CL extends Library {
		int clGetPlatformIDs(int n, Pointer[] platforms, int[] count);
		int clGetDeviceIDs(Pointer platform, long type, int n, Pointer[] devices, int[] count);
		int clGetDeviceInfo(Pointer device, int param, long size, byte[] value, Pointer len);
		Pointer clCreateContext(Pointer props, int n, Pointer[] devices, Pointer notify, Pointer user, int[] err);
		Pointer clCreateCommandQueue(Pointer context, Pointer device, long props, int[] err);
		Pointer clCreateProgramWithSource(Pointer context, int count, String[] source, Pointer lengths, int[] err);
		int clBuildProgram(Pointer program, int count, Pointer[] devices, String options, Pointer notify, Pointer user);
		int clGetProgramBuildInfo(Pointer program, Pointer device, int param, long size, byte[] value, Pointer len);
		Pointer clCreateKernel(Pointer program, String name, int[] err);
		Pointer clCreateBuffer(Pointer context, long flags, long size, Pointer data, int[] err);
		int clSetKernelArg(Pointer kernel, int index, long size, Pointer value);
		int clEnqueueWriteBuffer(Pointer queue, Pointer buffer, int blocking, long offset, long size, Pointer src, int count, Pointer waits, Pointer event);
		int clEnqueueNDRangeKernel(Pointer queue, Pointer kernel, int dim, Pointer offset, long[] global, Pointer local, int count, Pointer waits, Pointer event);
		int clEnqueueReadBuffer(Pointer queue, Pointer buffer, int blocking, long offset, long size, Pointer dst, int count, Pointer waits, Pointer event);
		int clFlush(Pointer queue);
		int clFinish(Pointer queue);
		int clReleaseMemObject(Pointer mem);
		int clReleaseKernel(Pointer kernel);
		int clReleaseProgram(Pointer program);
		int clReleaseCommandQueue(Pointer queue);
		int clReleaseContext(Pointer context);
	}

	private final ArrayDeque<Runnable> cleanup = new ArrayDeque<>();
	private final CL cl;
	private final Pointer context, queue, kernel, input, output;
	private final Memory upload, download;
	private final long[] global = new long[1];
	final String deviceName;

	OpenClKernel(float[] constants, int maxInput, int maxOutput) throws IOException {
		if (Native.SIZE_T_SIZE != 8) throw new UnsupportedOperationException("OpenCL needs a 64-bit JVM");
		String source;
		try (var stream = OpenClKernel.class.getResourceAsStream("/dev/winter/seedlod/surface.cl")) {
			if (stream == null) throw new IOException("Missing surface.cl");
			source = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
		}
		this.cl = Native.load("OpenCL", CL.class);
		Pointer[] devices = {this.gpu()};
		byte[] name = new byte[256];
		check(this.cl.clGetDeviceInfo(devices[0], 0x102B, name.length, name, null));
		this.deviceName = Native.toString(name);
		int[] err = new int[1];
		try {
			this.context = this.cl.clCreateContext(null, 1, devices, null, null, err);
			check(err[0]);
			this.cleanup.push(() -> this.cl.clReleaseContext(this.context));
			this.queue = this.cl.clCreateCommandQueue(this.context, devices[0], 0, err);
			check(err[0]);
			this.cleanup.push(() -> this.cl.clReleaseCommandQueue(this.queue));
			Pointer program = this.cl.clCreateProgramWithSource(this.context, 1, new String[]{source}, null, err);
			check(err[0]);
			this.cleanup.push(() -> this.cl.clReleaseProgram(program));
			int status = this.cl.clBuildProgram(program, 1, devices, "-cl-std=CL1.2", null, null);
			if (status != 0) {
				byte[] log = new byte[16384];
				this.cl.clGetProgramBuildInfo(program, devices[0], 0x1183, log.length, log, null);
				throw new IOException("OpenCL build " + status + " " + Native.toString(log));
			}
			this.kernel = this.cl.clCreateKernel(program, "surface", err);
			check(err[0]);
			this.cleanup.push(() -> this.cl.clReleaseKernel(this.kernel));
			try (Memory data = new Memory(4L * constants.length)) {
				data.write(0, constants, 0, constants.length);
				this.buffer(0, 4 | 32, constants.length, data); // READ_ONLY | COPY_HOST_PTR
			}
			this.input = this.buffer(1, 4, maxInput, null);
			this.output = this.buffer(2, 2, maxOutput, null);
			this.upload = new Memory(4L * maxInput);
			this.cleanup.push(this.upload::close);
			this.download = new Memory(4L * maxOutput);
			this.cleanup.push(this.download::close);
			this.cleanup.push(() -> this.cl.clFinish(this.queue));
		} catch (Throwable failure) {
			this.close();
			throw failure;
		}
	}

	private Pointer gpu() {
		int[] count = new int[1];
		check(this.cl.clGetPlatformIDs(0, null, count));
		Pointer[] platforms = new Pointer[count[0]];
		check(this.cl.clGetPlatformIDs(platforms.length, platforms, null));
		Pointer[] devices = new Pointer[1];
		for (Pointer platform : platforms) {
			if (this.cl.clGetDeviceIDs(platform, 4, 1, devices, null) == 0) return devices[0]; // GPU only
		}
		throw new IllegalStateException("No OpenCL GPU");
	}

	private Pointer buffer(int arg, long flags, int floats, Pointer initial) {
		int[] err = new int[1];
		Pointer mem = this.cl.clCreateBuffer(this.context, flags, floats * 4L, initial, err);
		check(err[0]);
		this.cleanup.push(() -> this.cl.clReleaseMemObject(mem));
		try (Memory handle = new Memory(Native.POINTER_SIZE)) {
			handle.setPointer(0, mem);
			check(this.cl.clSetKernelArg(this.kernel, arg, handle.size(), handle));
		}
		return mem;
	}

	void submit(float[] src, int floats, int count) {
		this.upload.write(0, src, 0, floats);
		this.global[0] = count;
		check(this.cl.clEnqueueWriteBuffer(this.queue, this.input, 0, 0, 4L * floats, this.upload, 0, null, null));
		check(this.cl.clEnqueueNDRangeKernel(this.queue, this.kernel, 1, null, this.global, null, 0, null, null));
		check(this.cl.clEnqueueReadBuffer(this.queue, this.output, 0, 0, 4L * count, this.download, 0, null, null));
		check(this.cl.clFlush(this.queue));
	}

	void finish(float[] dst, int count) {
		check(this.cl.clFinish(this.queue));
		this.download.read(0, dst, 0, count);
	}

	private static void check(int status) {
		if (status != 0) throw new IllegalStateException("OpenCL error " + status);
	}

	@Override
	public void close() {
		while (!this.cleanup.isEmpty()) this.cleanup.pop().run();
	}
}
