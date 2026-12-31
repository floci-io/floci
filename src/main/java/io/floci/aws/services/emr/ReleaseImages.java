package io.floci.aws.services.emr;

/**
 * The images a cluster runs in, in the EMR {@code docker} runner mode: its release's EMR Serverless image with its EMR
 * Serverless Hive image's HDFS, MapReduce and YARN added, and for a cluster with Hive its Hive too, for one with Pig
 * Tez and Apache Pig, as an EMR cluster's nodes hold every application it installs. A release of the AWS runtime for
 * Apache Spark, which has no Hive image, has one, with the Hadoop of another release's kept apart.
 * {@link EmrReleaseImages} is the Docker implementation, and a test supplies its own.
 */
public interface ReleaseImages {

    /**
     * The id of the image of {@code releaseLabel} made of {@code sparkImage} and {@code hiveImage}, with Hive or with
     * Hadoop's services alone, and with Pig or without, made first when the Docker daemon does not have it, which may
     * take as long as pulling the two, and downloading Pig; a failure is thrown.
     */
    default String image(String releaseLabel, String sparkImage, String hiveImage, boolean withHive,
                         boolean withPig) {
        return image(releaseLabel, sparkImage, hiveImage, Contents.of(withHive, withPig));
    }

    /**
     * {@link #image(String, String, String, boolean, boolean)}, with what else {@code contents} names, which
     * downloading or pulling it may take long too.
     */
    String image(String releaseLabel, String sparkImage, String hiveImage, Contents contents);

    /**
     * The step or the bootstrap that {@link #image} gave {@code imageId} to has ended, so a newer image of its kind may
     * remove it; until then it stays, as no container of it may be there yet to keep it. Once for each id given.
     */
    default void released(String imageId) {
    }

    /**
     * What a cluster's image holds beside its release's Spark and its Hive image's HDFS, MapReduce and YARN: Hive where
     * {@code hive}, Tez and Apache Pig where {@code pig}, Apache Sqoop where {@code sqoop}, Apache HBase and ZooKeeper
     * where {@code hbase}, Apache Phoenix with its Query Server too where {@code phoenix}, Apache Livy's server where
     * {@code livy}, Apache Zeppelin's server where {@code zeppelin}, Apache Oozie's where {@code oozie}, and EMR's
     * command for the CLI of {@code engine}, the query engine of {@code engineImage}, unless that is null, and EMR's
     * Flink, from {@code flinkImage}, unless that is null. Built from {@link #HADOOP} with a {@code with} method for
     * each part, so each call names the parts it sets.
     */
    record Contents(boolean hive, boolean pig, boolean sqoop, boolean hbase, boolean phoenix, boolean livy,
                    boolean zeppelin, boolean oozie, EmrQueryEngine engine, String engineImage, String flinkImage) {

        /** Hadoop's services alone. */
        static final Contents HADOOP = new Contents(false, false, false, false, false, false, false, false, null,
                null, null);

        /** Hive or Hadoop's services alone, and Pig or not, with nothing else. */
        static Contents of(boolean hive, boolean pig) {
            return HADOOP.withHive(hive).withPig(pig);
        }

        Contents withHive(boolean hive) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withPig(boolean pig) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withSqoop(boolean sqoop) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withHbase(boolean hbase) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withPhoenix(boolean phoenix) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withLivy(boolean livy) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withZeppelin(boolean zeppelin) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        Contents withOozie(boolean oozie) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        /** With EMR's command for the CLI of {@code engine}, from {@code engineImage}; none where that is null. */
        Contents withEngine(EmrQueryEngine engine, String engineImage) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }

        /** With EMR's Flink, from {@code flinkImage}; none where that is null. */
        Contents withFlink(String flinkImage) {
            return new Contents(hive, pig, sqoop, hbase, phoenix, livy, zeppelin, oozie, engine, engineImage,
                    flinkImage);
        }
    }
}
