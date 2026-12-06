(ns sched-tbd-app.components.projects
  "Choosing which project this panel is for. Fetched over HTTP rather than the websocket
   because the socket connects *as* a project -- there is nothing to ask over it until a
   project has been chosen. Choosing is navigation: the URL is what says which project."
  (:require
   ["@mui/material/Box$default" :as Box]
   ["@mui/material/Button$default" :as Button]
   ["@mui/material/Chip$default" :as Chip]
   ["@mui/material/Dialog$default" :as Dialog]
   ["@mui/material/DialogActions$default" :as DialogActions]
   ["@mui/material/DialogContent$default" :as DialogContent]
   ["@mui/material/DialogContentText$default" :as DialogContentText]
   ["@mui/material/DialogTitle$default" :as DialogTitle]
   ["@mui/material/Stack$default" :as Stack]
   ["@mui/material/TextField$default" :as TextField]
   ["@mui/material/List$default" :as List]
   ["@mui/material/ListItemButton$default" :as ListItemButton]
   ["@mui/material/ListItemText$default" :as ListItemText]
   ["@mui/material/Typography$default" :as Typography]
   [clojure.edn :as edn]
   [helix.core :refer [defnc $ <>]]
   [helix.hooks :as hooks]
   [sched-tbd-app.fmt :as fmt]))

(defn fetch-projects!
  "GET /panel/api/projects and hand {:projects [..]} to k."
  [k]
  (-> (js/fetch "/panel/api/projects")
      (.then (fn [r] (.text r)))
      (.then (fn [t] (k (edn/read-string t))))
      (.catch (fn [e] (js/console.warn "schedTBD panel: could not list projects" e)))))

(defn open-project!
  [pid]
  (set! (.-href js/location) (str "/panel/?pid=" (name pid))))

(defn create-project!
  "POST a new project and open it. The expert makes their own project here: the orchestrator's
   sur_start_expert makes a project with a simulated expert, which is not what someone
   describing their own shop wants."
  [nm k]
  (-> (js/fetch "/panel/api/projects"
                #js {:method "POST" :body (pr-str {:name nm})})
      (.then #(.text %))
      (.then #(k (edn/read-string %)))
      (.catch (fn [e] (js/console.warn "schedTBD panel: could not create project" e)
                (k {:ok? false :message "Could not reach the server."})))))

(defnc NewProjectDialog
  [{:keys [open on-close]}]
  (let [[nm set-nm] (hooks/use-state "")
        [problem set-problem] (hooks/use-state nil)]
    ($ Dialog {:open (boolean open) :onClose on-close :fullWidth true :maxWidth "sm"}
       ($ DialogTitle {} "New project")
       ($ DialogContent {}
          ($ DialogContentText {:sx #js {:mb 2}}
             "Name it after the plant or the product line. You will be interviewed about how "
             "scheduling works there, and the answers become the project.")
          ($ TextField {:autoFocus true :fullWidth true :label "Project name"
                        :value nm
                        :error (some? problem)
                        :helperText problem
                        :onChange (fn [e] (set-problem nil) (set-nm (.. e -target -value)))
                        :onKeyDown (fn [e] (when (= "Enter" (.-key e))
                                             (.preventDefault e)
                                             (create-project! nm (fn [r] (if (:ok? r)
                                                                           (open-project! (:pid r))
                                                                           (set-problem (:message r)))))))}))
       ($ DialogActions {}
          ($ Button {:onClick on-close} "Cancel")
          ($ Button {:variant "contained" :disabled (empty? (.trim nm))
                     :onClick #(create-project! nm (fn [r] (if (:ok? r)
                                                             (open-project! (:pid r))
                                                             (set-problem (:message r)))))}
             "Create")))))

(defnc ProjectList
  "The chooser shown when the URL names no project."
  []
  (let [[state set-state] (hooks/use-state nil)
        [new-open set-new-open] (hooks/use-state false)]
    (hooks/use-effect :once (fetch-projects! set-state))
    ($ Box {:sx #js {:p 3 :maxWidth 900 :mx "auto"}}
       ($ Stack {:direction "row" :justifyContent "space-between" :alignItems "center" :sx #js {:mb 1}}
          ($ Typography {:variant "h6"} "Choose a project")
          ($ Button {:variant "contained" :onClick #(set-new-open true)} "New project"))
       ($ NewProjectDialog {:open new-open :on-close #(set-new-open false)})
       (if-let [projects (seq (:projects state))]
         ($ List {}
            (for [p projects]
              ($ ListItemButton {:key (str (:id p))
                                 :onClick #(open-project! (:id p))
                                 :divider true}
                 ($ ListItemText
                    {:primary (<> (str (:name p) "  ")
                                  ($ Typography {:component "span" :variant "caption"
                                                 :color "text.secondary"}
                                     (str (:id p)))
                                  (when (:surrogate? p)
                                    ($ Chip {:label "surrogate expert" :size "small" :variant "outlined"
                                             :sx #js {:ml 1}})))
                     :secondary (str (or (:msg-cnt p) 0) " messages"
                                     (when-let [t (:last-time p)]
                                       (str "  ·  last active " (fmt/ago t))))}))))
         ($ Typography {:variant "body2" :color "text.secondary"}
            (if state
              "No projects yet. Use “New project” above to start one."
              "Loading…"))))))
