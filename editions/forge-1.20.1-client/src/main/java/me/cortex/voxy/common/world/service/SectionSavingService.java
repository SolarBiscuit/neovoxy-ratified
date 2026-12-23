package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.Service;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;

import java.util.concurrent.ConcurrentLinkedDeque;

//TODO: add an option for having synced saving, that is when call enqueueSave, that will instead, instantly
// save to the db, this can be useful for just reducing the amount of thread pools in total
// might have some issues with threading if the same section is saved from multiple threads?
public class SectionSavingService {
    private static final int SOFT_MAX_QUEUE_SIZE = 5_000;
    private static final int MAX_SAVE_RETRIES = 1;

    private final Service service;
    //NOTE: identity equality, entries are removed by identity when a submit fails
    private static final class SaveEntry {
        final WorldEngine engine;
        final WorldSection section;
        final int attempt;
        SaveEntry(WorldEngine engine, WorldSection section, int attempt) {
            this.engine = engine;
            this.section = section;
            this.attempt = attempt;
        }
    }
    private final ConcurrentLinkedDeque<SaveEntry> saveQueue = new ConcurrentLinkedDeque<>();

    public SectionSavingService(ServiceManager sm) {
        this.service = sm.createServiceNoCleanup(() -> this::processJob, 100, "Section saving service");
    }

    private void processJob() {
        var task = this.saveQueue.poll();
        if (task == null) {
            return;//Entry was reclaimed by a failed submit
        }
        this.processEntry(task);
    }

    private void processEntry(SaveEntry task) {
        var section = task.section;
        section.assertNotFree();
        boolean requeued = false;
        try {
            //Unmark it dirty here (if it wasnt or w/e) so that it doesnt pointlessly resave (in theory this should be safe to do)
            if (section.exchangeIsInSaveQueue(false)) {
                section.setNotDirty();//do after the atomic exchange
                task.engine.storage.saveSection(section);
            } else {
                section.setNotDirty();
            }
        } catch (Throwable e) {//1.48.0 (M14): errors too (out of memory while compressing kept the section loaded for good)
            Logger.error("Voxy saver had an exception while executing please check logs and report error", e);
            requeued = this.tryRequeue(task);
        } finally {
            if (!requeued) {
                section.release();
            }
        }
    }

    //On a failed save, mark the section dirty again and give it one more (bounded) attempt, the section ref is handed over to the new entry
    // returns true if the ref was handed over
    private boolean tryRequeue(SaveEntry task) {
        var section = task.section;
        if (task.attempt >= MAX_SAVE_RETRIES || !this.service.isLive() || !task.engine.isLive()) {
            Logger.error("Voxy failed to save section " + WorldEngine.pprintPos(section.key) + ", giving up, the changes to it are lost");
            return false;
        }
        //Claim the save queue slot before marking dirty so no one else enqueues it in between
        if (!section.exchangeIsInSaveQueue(true)) {
            return false;//Someone else already has it queued
        }
        section.markDirty();
        var entry = new SaveEntry(task.engine, section, task.attempt + 1);
        this.saveQueue.add(entry);
        if (this.service.execute()) {
            return true;
        }
        if (this.saveQueue.removeLastOccurrence(entry)) {
            //Service stopping, we wont retry anymore, undo the state so the section can unload
            section.setNotDirty();
            section.exchangeIsInSaveQueue(false);
            Logger.error("Voxy failed to save section " + WorldEngine.pprintPos(section.key) + ", giving up, the changes to it are lost");
            return false;
        }
        return true;//Someone else (the shutdown drain) took the entry and will release it
    }

    /*
    public void enqueueSave(WorldSection section) {
        if (section._getSectionTracker() != null && section._getSectionTracker().engine != null) {
            this.enqueueSave(section._getSectionTracker().engine, section);
        } else {
            Logger.error("Tried saving world section, but did not have world associated");
        }
    }*/

    public boolean enqueueSave(WorldEngine in, WorldSection section, boolean nonBlocking, boolean sectionAlreadyAcquired) {
        //If its not enqueued for saving then enqueue it
        if (section.exchangeIsInSaveQueue(true)) {
            if (!sectionAlreadyAcquired) {
                section.acquire(); //Acquire the section for use
            }

            //Hard limit the save count to prevent OOM. 1.48.0 (M14): never on the game's own threads, compressing and
            // writing sections there was a stutter; they add one section at a time, the workers that fill the queue still help
            if ((!nonBlocking) && this.getTaskCount() > SOFT_MAX_QUEUE_SIZE && !isGameThread()) {
                //wait a bit
                Thread.yield();
                /*
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }*/
                //If we are still full, process entries in the queue ourselves instead of waiting for the service
                while (this.getTaskCount() > SOFT_MAX_QUEUE_SIZE && this.service.isLive()) {
                    if (!this.service.steal()) {
                        break;
                    }
                    this.processJob();
                }
            }

            var entry = new SaveEntry(in, section, 0);
            this.saveQueue.add(entry);
            if (this.service.execute()) {
                return true;
            }
            if (!this.saveQueue.removeLastOccurrence(entry)) {
                return true;//The shutdown drain already took the entry, it saves and releases it
            }
            //The service is stopping, save synchronously so the data isnt lost
            // NOTE: does not release the caller provided ref here, as the caller may hold a section tracker lock (nonBlocking)
            this.saveSync(in, section);
            if (!sectionAlreadyAcquired) {
                section.release();//Release the ref we acquired above, the caller still holds its own ref so this never unloads
            }
            return false;//Caller still owns its ref (when sectionAlreadyAcquired)
        }
        return false;
    }

    private static boolean isGameThread() {
        return com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread()
                || Thread.currentThread().getThreadGroup() == net.minecraftforge.fml.util.thread.SidedThreadGroups.SERVER;
    }

    private void saveSync(WorldEngine in, WorldSection section) {
        try {
            if (section.exchangeIsInSaveQueue(false)) {
                section.setNotDirty();
                in.storage.saveSection(section);
            } else {
                section.setNotDirty();
            }
        } catch (Throwable e) {
            Logger.error("Voxy saver had an exception while synchronously saving section " + WorldEngine.pprintPos(section.key) + ", the changes to it are lost", e);
        }
    }

    public void shutdown() {
        if (this.service.numJobs() != 0) {
            Logger.error("Voxy section saving still in progress, estimated " + this.service.numJobs() + " sections remaining.");
            this.service.blockTillEmpty();
        }
        this.service.shutdown();
        //Manually save any remaining entries
        SaveEntry entry;
        while ((entry = this.saveQueue.poll()) != null) {
            this.processEntry(entry);
        }
    }

    public int getTaskCount() {
        return this.service.numJobs();
    }
}
