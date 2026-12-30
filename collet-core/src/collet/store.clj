(ns collet.store)


;; zprint 1.2.9 repeatedly grows whitespace around protocol method docstrings.
;!zprint {:format :off}


(defprotocol PipelineStore
  "Save and load compiled pipeline revisions."
  (save-pipeline! [store ctx pipeline])
  (load-pipeline [store name]
                 [store name version]))


(defprotocol RunStore
  "Persist runs, task runs, and their artifact metadata."
  (close! [store])
  (create-run! [store run task-runs]
   "Create a run and its tasks, returning the committed run. The run ID must be unused.")
  (get-run [store run-id])
  (get-task-runs [store run-id])
  (update-run! [store run-id changes]
   "Update non-reference run fields and return the run as committed by this write.")
  (update-task! [store task-id changes]
   "Update non-reference task fields and return the task as committed by this write.")
  (complete-task! [store task-id completion]
   "Commit task completion and any output reference and artifact metadata together.")
  (finalize-run! [store run-id run-changes retained-task-ids]
   "Apply non-reference run field changes and release artifacts for tasks outside retained-task-ids.
    Return the updated run and the released artifacts' pre-retraction metadata.")
  (get-artifact [store artifact-id]
   "Return artifact metadata."))


(defprotocol CatalogStore
  "Browse and inspect saved pipelines and run history. Listing methods accept
   a numeric limit or a page map with :limit and optional :cursor."
  (list-pipelines [store page]
   "Lists saved revision summaries, newest first.")
  (list-runs [store page]
   "Lists run summaries, newest first.")
  (get-task-output [store task-id])
  (get-lineage [store task-id direction])
  (delete-pipeline! [store name options]
   "Delete selected saved definitions and their terminal run history."))


(defprotocol DraftStore
  "Durable raw authoring source. Revisions are immutable. Writes compare expected revisions."
  (create-draft! [store draft])
  (list-drafts [store limit])
  (get-draft [store id]
             [store id revision])
  (draft-history [store id limit])
  (update-draft!
   [store id expected-revision source author summary]
   [store id expected-revision source author summary metadata]
   "Return the draft fields asserted by the edit, or {} when the source matches.
    Metadata may include :expected-draft to compare the full prior snapshot.")
  (delete-draft! [store id expected-revision]))


;!zprint {:format :on}
