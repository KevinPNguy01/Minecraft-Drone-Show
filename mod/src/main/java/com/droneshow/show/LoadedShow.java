package com.droneshow.show;

/** A parsed show plus the exact file it came from, which the server sends to clients. */
public record LoadedShow(DroneShow show, byte[] bytes, String hash) {
}
