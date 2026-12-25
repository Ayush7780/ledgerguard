package dev.ledgerguard.investigation;

interface Investigator {
    String name();

    Finding investigate(CaseFile file);
}
