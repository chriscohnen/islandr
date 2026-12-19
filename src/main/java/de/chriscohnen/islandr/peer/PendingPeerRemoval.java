package de.chriscohnen.islandr.peer;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** A key Islandr set on the interface once and still owes a removal for (peer-kernel-drift). */
@Entity
@Table(name = "pending_peer_removals")
public class PendingPeerRemoval extends PanacheEntityBase {

    @Id
    @Column(name = "public_key", nullable = false)
    public String publicKey;

    @Column(name = "created_at", nullable = false)
    public Instant createdAt;
}
