package fi.dy.masa.litematica.schematic.placement;

import java.util.ArrayDeque;
import java.util.ConcurrentModificationException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;

import fi.dy.masa.malilib.config.options.ConfigInteger;
import fi.dy.masa.malilib.interfaces.IThreadDaemonHandler;
import fi.dy.masa.malilib.util.MathUtils;
import fi.dy.masa.malilib.util.thread.ThreadExecutorPair;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.Reference;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.render.LitematicaRenderer;

public class PlacementManagerDaemonHandler implements IThreadDaemonHandler<PlacementManagerTask>
{
	public static final PlacementManagerDaemonHandler INSTANCE = new PlacementManagerDaemonHandler();
	public static final int MIN_PLATFORM_THREADS = 2;                       // The hard min limit of usable Threads
	public static final int MAX_PLATFORM_THREADS = calculateMaxThreads();   // The hard max limit of usable Threads
	private static final float TASK_INTERVAL = 1.50F;                       // The amount of time in between task check updates
	private boolean useVirtual = false;
	private final String namePrefix = Reference.MOD_NAME+" Placement Manager";
	private int threadCount;
	private final ConcurrentHashMap<String, ThreadExecutorPair<PlacementManagerTask>> threadMap;
	private final Long2ObjectLinkedOpenHashMap<PlacementManagerTask> queueRebuild = new Long2ObjectLinkedOpenHashMap<>();
	private final LongOpenHashSet runningRebuilds = new LongOpenHashSet();
	private final Long2ObjectOpenHashMap<PlacementManagerTask> rebuildAgain = new Long2ObjectOpenHashMap<>();
	private final ArrayDeque<PlacementManagerTask> queueOther = new ArrayDeque<>();
	private final ReentrantLock lock = new ReentrantLock();
	private long lastTick;
	private volatile boolean processing = false;
	private boolean forceStop = false;

	private static int calculateMaxThreads()
	{
		final int count = (Runtime.getRuntime().availableProcessors() / 4);
		final int result = MathUtils.max(count, MIN_PLATFORM_THREADS);
		Litematica.LOGGER.info("Placement Manager calculated thread limit: [{}]", String.format("%02d/%02d", MIN_PLATFORM_THREADS, result));
		return result;
	}

	private int calculateDefaultSafeThreadCount()
	{
		final int result = this.getThreadCountSafe();
		this.useVirtual = result < 1;
		return MathUtils.clamp(result, MIN_PLATFORM_THREADS, MAX_PLATFORM_THREADS);
	}

	private PlacementManagerDaemonHandler()
	{
		this.threadCount = MathUtils.max(MAX_PLATFORM_THREADS, MIN_PLATFORM_THREADS);
		this.threadMap = new ConcurrentHashMap<>(this.threadCount, 0.9f, 1);
		this.lastTick = System.currentTimeMillis();
	}

	private synchronized void buildThreadMap()
	{
		// Only build when empty
		if (this.threadMap.isEmpty())
		{
			if (this.forceStop) { return; }
			this.lock.lock();

			try
			{
				final int count = this.getClampedThreadCount(this.threadCount);

				for (int i = 0; i < count; i++)
				{
					final String name = count > 1 ? this.namePrefix + " " + (i + 1) : this.namePrefix;
					this.threadMap.put(name, this.threadFactory(name, this.useVirtual, new PlacementManagerDaemonExecutor()));
				}
			}
			finally
			{
				this.lock.unlock();
			}
		}
	}

	@Override
	public String getName()
	{
		return this.namePrefix;
	}

	private int getClampedThreadCount(final int count)
	{
		return MathUtils.clamp(count, MIN_PLATFORM_THREADS, MAX_PLATFORM_THREADS);
	}

	private int getConfiguredThreadCount()
	{
		int count = Configs.Generic.PLACEMENT_MANAGER_THREAD_COUNT.getIntegerValue();

		if (count < MIN_PLATFORM_THREADS)
		{
			count = MathUtils.max(this.calculateDefaultSafeThreadCount(), MIN_PLATFORM_THREADS);
		}

		return this.getClampedThreadCount(count);
	}

	public void resetThreadCount(ConfigInteger config, boolean noBuild)
	{
		int count = this.getConfiguredThreadCount();
		final int lastCount = this.getClampedThreadCount(config.getLastIntegerValue());

		if (count != lastCount || this.threadCount != count)
		{
			this.stop();
			this.lock.lock();

			try
			{
				if (this.useVirtual || count < MIN_PLATFORM_THREADS)
				{
					count = MIN_PLATFORM_THREADS;
				}

//				Litematica.LOGGER.error("CPU Count: {} / Safe Count: {}", Runtime.getRuntime().availableProcessors(), this.calculateDefaultSafeThreadCount());
				Litematica.LOGGER.info("Resetting Placement Manager Thread count from config change [{} -> {}]", lastCount, count);

				synchronized (this.threadMap)
				{
					this.threadMap.clear();
				}
			}
			finally
			{
				this.threadCount = this.getClampedThreadCount(count);
				this.lock.unlock();
				this.gc();
			}

			if (!noBuild)
			{
				this.buildThreadMap();
				this.start();
			}
		}
	}

	public void checkThreadCount(boolean noBuild)
	{
//		Litematica.LOGGER.error("checkThreadCount(): count: {} // SAFE: {} // configured: {}", this.threadCount, this.calculateDefaultSafeThreadCount(), this.getConfiguredThreadCount());
		if (this.threadCount != this.getConfiguredThreadCount())
		{
			this.resetThreadCount(Configs.Generic.PLACEMENT_MANAGER_THREAD_COUNT, noBuild);
		}

		if (this.threadMap.isEmpty() && !noBuild)
		{
			this.gc();
			this.buildThreadMap();
		}
	}

	@Override
	public void start()
	{
		if (this.forceStop) { return; }
		Litematica.LOGGER.info("Starting [{}] Placement Manager Daemon threads", this.threadMap.size());
		Set<String> keys = this.threadMap.keySet();

		for (String key : keys)
		{
			ThreadExecutorPair<PlacementManagerTask> pair = this.threadMap.get(key);

			try
			{
				this.safeStart(pair);
			}
			catch (ConcurrentModificationException cme)
			{
				// Busy
			}
			catch (IllegalStateException is)
			{
				this.lock.lock();

				try
				{
					// Terminated
					pair = this.threadFactory(key, this.useVirtual, new PlacementManagerDaemonExecutor());
					pair.thread().start();

					synchronized (this.threadMap)
					{
						this.threadMap.replace(key, pair);
					}
				}
				finally
				{
					this.lock.unlock();
				}
			}
			catch (RuntimeException re)
			{
				// Already Running
			}
			catch (Exception ignored) {}
		}
	}

	@Override
	public void stop()
	{
		Litematica.LOGGER.info("Stopping [{}] Placement Manager Daemon threads", this.threadMap.size());
		Set<String> keys = this.threadMap.keySet();

		for (String key : keys)
		{
			ThreadExecutorPair<PlacementManagerTask> pair = this.threadMap.get(key);

			try
			{
				this.safeStop(pair);
			}
			catch (ConcurrentModificationException cme)
			{
				// Busy
				Litematica.LOGGER.warn("Thread [{}] is currently busy, and shouldn't be stopped", key);
			}
			catch (IllegalStateException is)
			{
				// Terminated already
			}
			catch (IllegalThreadStateException is)
			{
				// Never started
			}
			catch (Exception ignored) {}
		}
	}

	@Override
	public void reset()
	{
		this.clearAllTasks();
	}

	@Override
	public synchronized void addTask(PlacementManagerTask newTask)
	{
		final boolean empty = !this.hasTasks();

		if (newTask instanceof PlacementManagerTaskRebuild)
		{
			long key = newTask.pos().pack();
			if (this.runningRebuilds.contains(key))
			{
				this.rebuildAgain.put(key, newTask);
				this.processing = true;
				return;
			}

			// Keep the first queue position when several changes request the same rebuild.
			this.queueRebuild.put(key, newTask);
		}
		else
		{
			this.queueOther.offer(newTask);
		}

		if (empty)
		{
			if (Reference.DEBUG_MODE)
			{
				Litematica.LOGGER.error("addTask: [EMPTY] Waking up threads...");
			}

			this.ensureThreadsAreAlive();
		}

		this.processing = true;
	}

	@Override
	public synchronized PlacementManagerTask getNextTask()
	{
		if (this.queueRebuild.isEmpty())
		{
			return this.queueOther.poll();
		}

		PlacementManagerTask task = this.queueRebuild.removeFirst();
		this.runningRebuilds.add(task.pos().pack());
		return task;
	}

	synchronized void finishRebuild(PlacementManagerTaskRebuild task)
	{
		long key = task.pos().pack();
		this.runningRebuilds.remove(key);
		PlacementManagerTask next = this.rebuildAgain.remove(key);
		if (next != null)
		{
			this.queueRebuild.put(key, next);
		}
	}

	protected synchronized int getTaskCount()
	{
		return this.queueRebuild.size() + this.queueOther.size();
	}

	@Override
	public synchronized boolean hasTasks()
	{
		return !this.queueRebuild.isEmpty() || !this.queueOther.isEmpty();
	}

	@Override
	public long getTaskInterval()
	{
		return MathUtils.floor(TASK_INTERVAL * 1000L);
	}

	@Override
	public void onClientTick(Minecraft mc)
	{
		if (this.forceStop) { return; }
		long now = System.currentTimeMillis();
		if (this.lastTick > now) this.lastTick = now;

		// Scheduled maintenance tasks
		if ((now - this.lastTick) > this.getTaskInterval())
		{
			if (mc.level != null)
			{
				if (this.processing && !this.hasAnyTasks())
				{
					Litematica.debugLog("PlacementManagerDaemonHandler:  All tasks complete");
//					DataManager.getSchematicPlacementManager().setVisibleSubChunksNeedsUpdate();
					LitematicaRenderer.getInstance().getWorldRenderer().markNeedsUpdate();
					this.processing = false;
				}

				// Scheduled updates if we have tasks
				this.ensureThreadsAreAlive();
			}

			this.lastTick = now;
		}
	}

	private void ensureThreadsAreAlive()
	{
		if (this.forceStop) { return; }
		final int count = this.getTaskCount();

		if (count > 0)
		{
			this.checkThreadCount(false);
			Litematica.debugLog("PlacementManagerDaemonHandler: {} tasks detected --> checking Thread states", count);
			Set<String> keySet = this.threadMap.keySet();

			for (String key : keySet)
			{
				ThreadExecutorPair<PlacementManagerTask> pair = this.threadMap.get(key);

				try
				{
					this.safeStart(pair);
				}
				catch (IllegalStateException is)
				{
					this.lock.lock();

					try
					{
						// Terminated (Replace)
						pair = this.threadFactory(key, this.useVirtual, new PlacementManagerDaemonExecutor());
						pair.thread().start();

						synchronized (this.threadMap)
						{
							this.threadMap.replace(key, pair);
						}
					}
					finally
					{
						this.lock.unlock();
					}
				}
				catch (RuntimeException ignored) {}
			}
		}
	}

	public boolean hasAnyRebuildTasksFor(ChunkPos pos)
	{
		return this.hasAnyRebuildTasksFor(pos.x(), pos.z());
	}

	public synchronized boolean hasAnyRebuildTasksFor(int cx, int cz)
	{
		long key = ChunkPos.pack(cx, cz);
		return this.queueRebuild.containsKey(key) || this.runningRebuilds.contains(key);
	}

	public synchronized boolean hasAnyTasks()
	{
		return this.hasTasks() || !this.runningRebuilds.isEmpty();
	}

	public synchronized boolean hasAnyTasksFor(int cx, int cz)
	{
		return this.hasAnyRebuildTasksFor(cx, cz) ||
				this.queueOther.stream().anyMatch(task -> task.cx() == cx && task.cz() == cz);
	}

	protected synchronized void removeAllTasksFor(int cx, int cz)
	{
		long key = ChunkPos.pack(cx, cz);
		this.queueRebuild.remove(key);
		this.rebuildAgain.remove(key);
		this.queueOther.removeIf(task -> task.cx() == cx && task.cz() == cz);
	}

	public synchronized String getDebugString()
	{
		return String.format("T: %02d RB: %03d O: %02d",
		                     this.threadMap.size(), this.queueRebuild.size(), this.queueOther.size());
	}

	public synchronized void clearAllTasks()
	{
		this.queueRebuild.clear();
		this.rebuildAgain.clear();
		this.queueOther.clear();
		this.processing = false;
	}

	@Override
	public void resetForceStop()
	{
		this.forceStop = false;
	}

	@Override
	public boolean isForceStop()
	{
		return this.forceStop;
	}

	@Override
	public void endAll()
	{
		this.forceStop = true;
		this.reset();
		this.stop();
		this.lock.lock();

		try
		{
			// Give the threads 50 ms to clean up.
			Thread.sleep(50L);

			synchronized (this.threadMap)
			{
				this.threadMap.clear();
			}
		}
		catch (InterruptedException e)
		{
			// NO-OP
		}
		finally
		{
			this.lock.unlock();
			this.gc();
		}
	}

	@Override
	public void close() throws Exception
	{
		this.endAll();
	}
}
