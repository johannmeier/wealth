package de.wsc.wealth.repository;

import de.wsc.wealth.domain.EtoroInstrument;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface EtoroInstrumentRepository extends JpaRepository<EtoroInstrument, Long> {
    Optional<EtoroInstrument> findByInstrumentId(long instrumentId);
    List<EtoroInstrument> findAllByOrderByNameAsc();
}
