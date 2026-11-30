package com.droneshow.show;

/** A show plus what the server sends to clients for it. */
public record LoadedShow(DroneShow show, byte[] bytes, String hash) {
}
