(ns sched-tbd-app.core
  "The expert panel: a project chooser, then the project's chat. Adapted from sched6, without its MiniZinc pane."
  (:require
   ["@mui/material/Box$default" :as Box]
   ["@mui/material/CssBaseline$default" :as CssBaseline]
   ["@mui/material/Link$default" :as Link]
   ["@mui/material/Stack$default" :as Stack]
   ["@mui/material/Typography$default" :as Typography]
   ["@mui/material/colors" :as colors]
   ["@mui/material/styles" :as styles]
   ["react-dom/client" :as react-dom]
   [applied-science.js-interop :as j]
   [helix.core :refer [defnc $ <>]]
   [sched-tbd-app.components.chat :refer [Chat]]
   [sched-tbd-app.components.keys :refer [KeyBanner]]
   [sched-tbd-app.components.projects :refer [ProjectList]]
   [sched-tbd-app.util :as util]
   [sched-tbd-app.ws :as ws]))

(def app-theme
  (styles/createTheme
   (j/lit {:palette {:background {:paper "#F0F0F0"}
                     :primary colors/blue
                     :secondary colors/grey}})))

(defnc Header
  []
  ($ Stack {:direction "row" :spacing 2 :alignItems "baseline"
            :sx #js {:px 2 :py 1 :borderBottom "1px solid #ddd"}}
     ($ Typography {:variant "h6"} "schedTBD")
     (when-let [pid (util/project-id)]
       (<> ($ Typography {:variant "body2" :color "text.secondary"} (str "project " pid))
           ($ Link {:component "button" :variant "body2"
                    :onClick #(set! (.-href js/location) "/panel/")}
              "change project")))))

(defnc App
  []
  (<>
   ($ CssBaseline)
   ($ styles/ThemeProvider {:theme app-theme}
      ($ Box {:sx #js {:height "100vh" :display "flex" :flexDirection "column"}}
         ($ Header)
         ($ KeyBanner)
         ($ Box {:sx #js {:flexGrow 1 :minHeight 0}}
            ;; No project in the URL means the expert has not chosen one yet.
            (if (util/project-id)
              ($ Chat)
              ($ ProjectList)))))))

(defonce root (atom nil))

(defn ^:dev/after-load start
  []
  (when-not @root
    (reset! root (react-dom/createRoot (js/document.getElementById "app"))))
  ;; With no project chosen there is nothing for a socket to be the expert of.
  (when (util/project-id) (ws/connect!))
  (.render @root ($ App)))

(defn ^:dev/before-load stop
  []
  (ws/stop!))
