package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.importers.IDataImporter;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

public class ImportManager {
    //TODO:
    //Taskbar.INSTANCE.setProgress(0,10000);
    //Taskbar.INSTANCE.setIsProgression();
    //Taskbar.INSTANCE.setProgress(a, Math.max(1, b));
    //Taskbar.INSTANCE.setIsNone();

    private final Map<WorldEngine, ImportTask> activeImporters = new HashMap<>();

    protected class ImportTask {
        protected final IDataImporter importer;
        protected long startTime;
        protected long timer;
        protected long updateEvery = 50;

        protected ImportTask(IDataImporter importer) {
            this.importer = importer;
            this.timer = System.currentTimeMillis();
        }

        private void start() {
            if (this.importer.isRunning()) {
                throw new IllegalStateException();
            }
            this.startTime = System.currentTimeMillis();
            this.importer.runImport(this::onUpdate, this::onCompleted);
        }

        protected boolean onUpdate(int completed, int outOf) {
            if (System.currentTimeMillis() - this.timer < this.updateEvery)
                return false;
            this.timer = System.currentTimeMillis();

            //TODO: THING

            return true;
        }

        protected void onCompleted(int total) {
            ImportManager.this.jobFinished(this);
        }

        protected void shutdown() {
            this.importer.shutdown();
        }

        //Called if start() threw, the task is discarded afterwards
        protected void onStartFailed() {
        }

        protected boolean isCompleted() {
            return !this.importer.isRunning();
        }
    }

    protected synchronized ImportTask createImportTask(IDataImporter importer) {
        return new ImportTask(importer);
    }

    public boolean tryRunImport(IDataImporter importer) {
        ImportTask task;
        synchronized (this) {
            {
                var importerTask = this.activeImporters.get(importer.getEngine());
                if (importerTask != null) {
                    if (!importerTask.isCompleted()) {
                        return false;
                    } else {
                        throw new IllegalStateException();
                    }
                }
            }
            task = this.createImportTask(importer);
            this.activeImporters.put(importer.getEngine(), task);
        }
        try {
            task.start();
        } catch (RuntimeException e) {
            //Dont leave a dead entry behind (it would block all further imports for this world) or a live service
            Logger.error("Failed to start import", e);
            synchronized (this) {
                this.activeImporters.remove(importer.getEngine(), task);
            }
            try {
                importer.shutdown();
            } catch (Exception e2) {
                Logger.error("Failed to shutdown importer after failed start", e2);
            }
            task.onStartFailed();
            return false;
        }
        return true;
    }

    public boolean makeAndRunIfNone(WorldEngine engine, Supplier<IDataImporter> factory) {
        try {
            engine.acquireRef();
            synchronized (this) {
                if (this.activeImporters.containsKey(engine)) {
                    return false;
                }
            }
            IDataImporter importer;
            try {
                importer = factory.get();
            } catch (RuntimeException e) {
                //The factory is responsible for cleaning up whatever it partially created; nothing was registered yet
                Logger.error("Failed to create importer", e);
                return false;
            }
            if (importer == null) {
                return false;
            }
            return this.tryRunImport(importer);
        } finally {
            engine.releaseRef();
        }
    }

    public boolean cancelImport(WorldEngine engine) {
        ImportTask task;
        synchronized (this) {
            task = this.activeImporters.get(engine);
            if (task == null) {
                return false;
            }
        }
        task.shutdown();
        synchronized (this) {
            this.activeImporters.remove(engine);
        }
        return true;
    }

    private synchronized void jobFinished(ImportTask task) {
        //if (!task.isCompleted()) {
        //    throw new IllegalStateException();
        //}

        var remTask = this.activeImporters.remove(task.importer.getEngine());
        if (remTask != null) {
            if (remTask != task) {
                throw new IllegalStateException();
            }
        }
    }
}
