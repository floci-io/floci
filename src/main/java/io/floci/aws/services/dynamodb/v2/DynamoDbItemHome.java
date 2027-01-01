package io.floci.aws.services.dynamodb.v2;

import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Where the items of a table are: in the records of its blocks ({@link DynamoDbMemoryHome}), or in files, and the
 * records have only their keys ({@link DynamoDbFileHome}). {@link DynamoDbBlockItems} does not know which. It guards
 * every change with its lock.
 */
interface DynamoDbItemHome {

    /** An item on its way into the table. */
    interface Arrival {

        /** What the record of the item holds. */
        DynamoDbItemFormat.Encoded record();

        /** Saves the item before its record is written, and fills the slots of the home in the record. */
        default void save(byte[] key, byte[][] slots) {
        }
    }

    /** Reads the items of one state of the table, also after later changes. */
    @FunctionalInterface
    interface Reader {
        DynamoDbItemBytes read(DynamoDbItemBlocks.Block[] blocks, long position);

        /** For rows that are likely to be needed together. */
        default Reader ofPage() {
            return this;
        }
    }

    /** The table as a vacuum of the home needs it. */
    interface Living {

        /** What the record of the item with this key holds. */
        DynamoDbItemFormat.Encoded record(byte[] key);

        /** The item has moved. This is in the slot of the home from now on. */
        void moved(byte[] key, byte[] slot);
    }

    /** Learns of the items that are there when a table is opened. */
    interface Found {

        /** What the slot of the home has for the item with this key, or null when there is none yet. */
        byte[] known(byte[] key);

        void item(byte[] key, DynamoDbItemFormat.Encoded record, byte[] slot);
    }

    /** How many slots each record has for the home. They are the first ones. */
    int slots();

    /** Prepares an item. It needs no lock. */
    Arrival arrival(JsonNode item, List<String> keyNames);

    /** What the record of an item holds that stays where it is. */
    DynamoDbItemFormat.Encoded record(JsonNode item, List<String> keyNames);

    Reader reader();

    /** The item of this record is not in the table any more. */
    void leave(DynamoDbItemBlocks.Block[] blocks, long position);

    /** @param keyNames the key attributes that the records hold */
    void vacuum(Living living, List<String> keyNames);

    /** @param keyNames the key attributes that the records hold */
    void load(List<String> keyNames, Found found);

    void drop();
}
