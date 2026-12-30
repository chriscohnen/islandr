package de.chriscohnen.islandr.web;

import de.chriscohnen.islandr.crypto.UnreadableSecretException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

/** Says that the encryption key is the problem, where a bare 500 would send the admin looking for a bug (BR-055). */
@Provider
public class UnreadableSecretMapper implements ExceptionMapper<UnreadableSecretException> {

    @Override
    public Response toResponse(UnreadableSecretException e) {
        return Response.status(Response.Status.CONFLICT).type(MediaType.TEXT_PLAIN).entity(e.getMessage()).build();
    }
}
