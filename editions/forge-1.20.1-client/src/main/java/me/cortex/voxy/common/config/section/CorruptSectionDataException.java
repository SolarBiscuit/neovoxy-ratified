package me.cortex.voxy.common.config.section;

//Thrown when stored section data cannot be decoded (e.g. corrupt compressed data), as opposed to a storage I/O failure
// the section serialization storage treats this as an unloadable (air) section instead of propagating it
public class CorruptSectionDataException extends RuntimeException {
    public CorruptSectionDataException(String message) {
        super(message);
    }

    public CorruptSectionDataException(String message, Throwable cause) {
        super(message, cause);
    }
}
