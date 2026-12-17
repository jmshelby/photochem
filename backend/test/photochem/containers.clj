(ns photochem.containers
  "The containers the integration tests need. Each starts the first time a test asks for it and is
   shared by the rest of the run (or REPL session). Testcontainers removes them when the JVM exits,
   even if it's killed."
  (:require [clojure.java.io :as io])
  (:import (com.github.dockerjava.api.command CreateContainerCmd)
           (com.github.dockerjava.api.model ExposedPort PortBinding Ports$Binding)
           (java.io File)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util List)
           (java.util.function Consumer)
           (org.testcontainers.containers GenericContainer)
           (org.testcontainers.containers.wait.strategy Wait)
           (org.testcontainers.images.builder ImageFromDockerfile)))

(set! *warn-on-reflection* true)

(defn- loopback-only
  "Publishes the port on 127.0.0.1, on any free port. Testcontainers' default is every interface."
  ^Consumer [port]
  (reify Consumer
    (accept [_ cmd]
      (.withPortBindings (.getHostConfig ^CreateContainerCmd cmd)
                         ^List (list (PortBinding. (Ports$Binding/bindIp "127.0.0.1") (ExposedPort/tcp port)))))))

(defn- temp-dir ^File []
  (.toFile (Files/createTempDirectory "photochem-aws-emulator" (make-array FileAttribute 0))))

(defn- start-aws-emulator []
  (let [port 9297
        ;; the image is kept, so only the first run downloads the emulator
        image (.withDockerfile (ImageFromDockerfile. "photochem-aws-emulator" false)
                               (.toPath (io/file "../docker/aws-emulator/Dockerfile")))
        container (doto (GenericContainer. image)
                    (.withExposedPorts ^"[Ljava.lang.Integer;" (into-array Integer [(int port)]))
                    (.withCreateContainerCmdModifier (loopback-only port))
                    (.waitingFor (Wait/forHealthcheck))
                    (.start))
        dir (doto (temp-dir) (.deleteOnExit))]
    (doseq [file ["ca.pem" "emulator_credentials"]
            :let [copy (io/file dir file)]]
      (.copyFileFromContainer container (str "/home/emulator/.aws/emulator/" port "/" file) (str copy))
      (.deleteOnExit copy))
    {:endpoint (str "https://" (.getHost container) ":" (.getMappedPort container port))
     :dir (str dir)}))

(def ^:private emulator (delay (start-aws-emulator)))

(defn aws-emulator
  "{:endpoint :dir}, as photochem.store.client/connect takes them."
  []
  @emulator)
