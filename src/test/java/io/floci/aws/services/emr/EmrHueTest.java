package io.floci.aws.services.emr;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.model.SessionCreds;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrHueTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Test
    void flocisIniPointsHueAtTheClustersHdfsAndYarnOnThePrimaryNodeWithItsKeyAndDatabaseOnTheClustersVolume() {
        assertEquals("""
                [desktop]
                secret_key=
                secret_key_script=cat /var/lib/hue/secret_key
                http_host=0.0.0.0
                http_port=8888
                [[database]]
                name=/var/lib/hue/desktop.db
                [hadoop]
                [[hdfs_clusters]]
                [[[default]]]
                fs_defaultfs=hdfs://ip-10-0-0-1.ec2.internal:8020
                webhdfs_url=http://ip-10-0-0-1.ec2.internal:9870/webhdfs/v1
                [[yarn_clusters]]
                [[[default]]]
                resourcemanager_host=ip-10-0-0-1.ec2.internal
                resourcemanager_api_url=http://ip-10-0-0-1.ec2.internal:8088
                proxy_api_url=http://ip-10-0-0-1.ec2.internal:8088
                history_server_api_url=http://ip-10-0-0-1.ec2.internal:19888
                spark_history_server_url=http://ip-10-0-0-1.ec2.internal:18080
                """, EmrHue.flociIni("ip-10-0-0-1.ec2.internal", true, false, false, false, 0, false, 0, false, 0,
                        false, null));
        // No Spark History Server where the cluster runs none.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 0, false, 0, false,
                null).endsWith("history_server_api_url=http://ip-10-0-0-1.ec2.internal:19888\n"));
    }

    @Test
    void flocisIniPointsHueAtTheClustersYarnOverHttpsWhereItServesItTakingItsCertificatesAsTheyAre() {
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", true, false, true, true, 0, false, 0, false, 0, false,
                null)
                .contains("""
                resourcemanager_api_url=https://ip-10-0-0-1.ec2.internal:8088
                proxy_api_url=https://ip-10-0-0-1.ec2.internal:8088
                history_server_api_url=https://ip-10-0-0-1.ec2.internal:19890
                ssl_cert_ca_verify=false
                spark_history_server_url=http://ip-10-0-0-1.ec2.internal:18080
                """));
        // Its Spark History Server on its HTTPS port where it serves HTTPS, alone among them as the cluster's YARN
        // keeps HTTP.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", true, true, false, false, 0, false, 0, false, 0, false,
                null)
                .endsWith("""
                history_server_api_url=http://ip-10-0-0-1.ec2.internal:19888
                ssl_cert_ca_verify=false
                spark_history_server_url=https://ip-10-0-0-1.ec2.internal:18480
                """));
        // Its JobHistory server keeps HTTP where the cluster's own mapred-site says so.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, true, false, 0, false, 0, false, 0, false,
                null)
                .endsWith("""
                proxy_api_url=https://ip-10-0-0-1.ec2.internal:8088
                history_server_api_url=http://ip-10-0-0-1.ec2.internal:19888
                ssl_cert_ca_verify=false
                """));
    }

    @Test
    void flocisIniPointsHuesNotebookAndOozieAndHiveEditorsAtTheClustersServersOnThePrimaryNode() {
        String ini = EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 8999, false, 11001, false,
                10010, false, null);
        assertTrue(ini.endsWith("""
                history_server_api_url=http://ip-10-0-0-1.ec2.internal:19888
                [spark]
                livy_server_url=http://ip-10-0-0-1.ec2.internal:8999
                [liboozie]
                oozie_url=http://ip-10-0-0-1.ec2.internal:11001/oozie
                [beeswax]
                hive_server_host=ip-10-0-0-1.ec2.internal
                hive_server_port=10010
                """), ini);
        // Each only where the cluster runs its server.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 11001, false, 0,
                false, null).endsWith("19888\n[liboozie]\noozie_url=http://ip-10-0-0-1.ec2.internal:11001/oozie\n"));
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 8999, false, 0, false, 0,
                false, null).endsWith("19888\n[spark]\nlivy_server_url=http://ip-10-0-0-1.ec2.internal:8999\n"));
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 0, false, 10000,
                false, null).endsWith(
                        "19888\n[beeswax]\nhive_server_host=ip-10-0-0-1.ec2.internal\nhive_server_port=10000\n"));
    }

    @Test
    void huesNotebookReachesALivyServingHttpsOverHttpsTakingItsCertificateAsItIs() {
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 8999, true, 0, false, 0,
                false, null).endsWith("19888\n[spark]\nlivy_server_url=https://ip-10-0-0-1.ec2.internal:8999\n"
                        + "ssl_cert_ca_verify=false\n"));
        // Its container gets Floci's ini so.
        ClusterStorage.SidecarStart start = new ClusterStorage.SidecarStart("ip-10-0-0-1.ec2.internal", "us-east-1",
                "http://floci:4566", new SessionCreds("ASIAFLOCI", "secret", "token"),
                new ClusterStorage.Yarn(4096, 4));
        assertTrue(new ClusterStorage.Hue("gethue/hue:4.11.0", 1024, 8888, false, "", 8999, true, 0, false, 0, false,
                EmrHue.HIVE_CONF, null).env(start).get(EmrHue.FLOCI_INI_VARIABLE)
                .contains("livy_server_url=https://ip-10-0-0-1.ec2.internal:8999\nssl_cert_ca_verify=false\n"));
    }

    @Test
    void huesOozieEditorReachesAnOozieServingHttpsOverHttpsTakingItsCertificateAsItIs() {
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 11443, true, 0,
                false, null).endsWith("19888\n[liboozie]\noozie_url=https://ip-10-0-0-1.ec2.internal:11443/oozie\n"
                        + "ssl_cert_ca_verify=false\n"));
        // Its container gets Floci's ini so.
        ClusterStorage.SidecarStart start = new ClusterStorage.SidecarStart("ip-10-0-0-1.ec2.internal", "us-east-1",
                "http://floci:4566", new SessionCreds("ASIAFLOCI", "secret", "token"),
                new ClusterStorage.Yarn(4096, 4));
        assertTrue(new ClusterStorage.Hue("gethue/hue:4.11.0", 1024, 8888, false, "", 0, false, 11443, true, 0, false,
                EmrHue.HIVE_CONF, null).env(start).get(EmrHue.FLOCI_INI_VARIABLE)
                .contains("oozie_url=https://ip-10-0-0-1.ec2.internal:11443/oozie\nssl_cert_ca_verify=false\n"));
    }

    @Test
    void huesHiveEditorReachesAHiveServer2ServingTlsOverTlsTakingItsCertificateAsItIs() {
        // Its certificate taken as it is, as those of the cluster's other servers Hue reaches over TLS.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 0, false, 10000,
                true, null).endsWith("[beeswax]\nhive_server_host=ip-10-0-0-1.ec2.internal\nhive_server_port=10000\n"
                        + "[[ssl]]\nvalidate=false\n"));
        // Hue tells that it does from the hive-site.xml it reads, as on EMR, where Hive's configuration is.
        assertEquals("""
                <?xml version="1.0"?>
                <configuration>
                <property>
                  <name>hive.server2.use.SSL</name>
                  <value>true</value>
                </property>
                </configuration>
                """, EmrHue.hiveSite());
    }

    @Test
    void huesContainerGetsTheHiveSiteItReadsWhereTheClustersHiveServer2ServesTlsAndNoneElse() {
        ClusterStorage.SidecarStart start = new ClusterStorage.SidecarStart("ip-10-0-0-1.ec2.internal", "us-east-1",
                "http://floci:4566", new SessionCreds("ASIAFLOCI", "secret", "token"),
                new ClusterStorage.Yarn(4096, 4));

        Map<String, String> overTls = new ClusterStorage.Hue("gethue/hue:4.11.0", 1024, 8888, false, "", 0, false, 0,
                false, 10000, true, "/etc/own-hive", null).env(start);
        Map<String, String> plain = new ClusterStorage.Hue("gethue/hue:4.11.0", 1024, 8888, false, "", 0, false, 0,
                false, 10000, false, EmrHue.HIVE_CONF, null).env(start);

        assertEquals(EmrHue.hiveSite(), overTls.get(EmrHue.HIVE_SITE_VARIABLE));
        assertEquals("/etc/own-hive", overTls.get(EmrHue.HIVE_CONF_VARIABLE));
        assertTrue(overTls.get(EmrHue.FLOCI_INI_VARIABLE)
                .contains("hive_server_port=10000\n[[ssl]]\nvalidate=false\n"));
        assertFalse(plain.containsKey(EmrHue.HIVE_SITE_VARIABLE));
        assertFalse(plain.containsKey(EmrHue.HIVE_CONF_VARIABLE));
        assertFalse(plain.get(EmrHue.FLOCI_INI_VARIABLE).contains("[[ssl]]"));
    }

    @Test
    void flocisIniPointsHuesS3BrowserAtTheRegionsS3HostThroughFlociWithTheSessionItGets() {
        SessionCreds session = new SessionCreds("ASIAFLOCIHUE", "s3cr3t/key+", "t0ken==");
        // A Region Hue's own list of locations lacks: its client still signs for the Region its host names.
        String ini = EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 0, false, 0,
                false, new EmrHue.S3("eu-south-2", "http://floci:4566", session));
        assertTrue(ini.endsWith("""
                history_server_api_url=http://ip-10-0-0-1.ec2.internal:19888
                [aws]
                [[aws_accounts]]
                [[[default]]]
                host=s3.eu-south-2.amazonaws.com
                proxy_address=floci
                proxy_port=4566
                is_secure=false
                access_key_id=ASIAFLOCIHUE
                secret_access_key=s3cr3t/key+
                security_token=t0ken==
                """), ini);
        // The Region's partition names its S3 host, as its client signs for the Region the host names.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 0, false, 0, false,
                new EmrHue.S3("cn-north-1", "http://172.17.0.1:4566", session))
                .contains("host=s3.cn-north-1.amazonaws.com.cn\nproxy_address=172.17.0.1\nproxy_port=4566\n"));
        // A value of Floci's own credentials that Hue would read as a list or a comment reaches it as given.
        assertTrue(EmrHue.flociIni("ip-10-0-0-1.ec2.internal", false, false, false, false, 0, false, 0, false, 0, false,
                new EmrHue.S3("us-east-1", "http://floci:4566", new SessionCreds("AKIAHOST", "a,b#c", "t0ken")))
                .contains("secret_access_key=\"a,b#c\"\n"));
    }

    @Test
    void aClustersHueIniIsTheSectionsItsNestedClassificationsNameAsTheReleaseGuidesExamplesNestThem() {
        // "Using Hue with a remote database in Amazon RDS".
        EmrHue.Section database = hueIni("""
                [{"Classification": "hue-ini", "Properties": {}, "Configurations": [{"Classification": "desktop",
                  "Properties": {}, "Configurations": [{"Classification": "database", "Properties": {"name": "dbname",
                  "user": "username", "password": "password", "host": "RDS instance hostname", "port": "3306",
                  "engine": "mysql"}, "Configurations": []}]}]}]""");
        assertEquals("""
                [desktop]
                [[database]]
                name=dbname
                user=username
                password=password
                host=RDS instance hostname
                port=3306
                engine=mysql
                """, EmrHue.clusterIni(database));
        // "Configure Hue for LDAP users": a section's own properties before its subsections, which Hue's ini format
        // would otherwise read them in, and a base DN's commas in quotes, as Hue's hue.ini writes one.
        EmrHue.Section ldap = hueIni("""
                [{"Classification": "hue-ini", "Configurations": [{"Classification": "desktop", "Properties": {},
                  "Configurations": [{"Classification": "ldap", "Properties": {}, "Configurations": [
                    {"Classification": "ldap_servers", "Properties": {}, "Configurations": [
                      {"Classification": "yourcompany", "Properties": {"base_dn": "DC=yourcompany,DC=hue,DC=com",
                        "ldap_url": "ldap://ldapurl", "search_bind_authentication": "true"}}]}]},
                    {"Classification": "auth", "Properties": {"backend": "desktop.auth.backend.LdapBackend"}}],
                  "Properties": {"time_zone": "UTC"}}]}]""");
        assertEquals("""
                [desktop]
                time_zone=UTC
                [[ldap]]
                [[[ldap_servers]]]
                [[[[yourcompany]]]]
                base_dn="DC=yourcompany,DC=hue,DC=com"
                ldap_url=ldap://ldapurl
                search_bind_authentication=true
                [[auth]]
                backend=desktop.auth.backend.LdapBackend
                """, EmrHue.clusterIni(ldap));
    }

    @Test
    void aLaterHueIniConfigurationWinsAndAValueOfMoreThanOneLineGoesInTripleQuotes() {
        EmrHue.Section merged = hueIni("""
                [{"Classification": "hue-ini", "Configurations": [{"Classification": "desktop",
                  "Properties": {"time_zone": "UTC", "http_port": "8889"}}]},
                 {"Classification": "core-site", "Properties": {"fs.trash.interval": "60"}},
                 {"Classification": "hue-ini", "Properties": {"top": "1"}, "Configurations": [
                   {"Classification": "desktop", "Properties": {"time_zone": "Europe/Paris",
                    "banner_top_html": "<b>one</b>\\n<i>two</i>"}},
                   {"Classification": "notebook", "Properties": {"show_notebooks": "true"}}]}]""");

        assertEquals("""
                top=1
                [desktop]
                time_zone=Europe/Paris
                http_port=8889
                banner_top_html='''<b>one</b>
                <i>two</i>'''
                [notebook]
                show_notebooks=true
                """, EmrHue.clusterIni(merged));
        assertEquals(8889, EmrHue.port(merged));
    }

    @Test
    void aValueHuesConfigObjWouldReadAsAListACommentOrLessIsQuotedAsConfigObjQuotesIt() {
        // A # starts a comment and a comma makes a list where a value is not quoted, and quotes or spaces at either end
        // are dropped; a value with a line break or both quotes needs triple quotes.
        EmrHue.Section values = hueIni("""
                [{"Classification": "hue-ini", "Configurations": [{"Classification": "desktop", "Configurations": [
                  {"Classification": "database", "Properties": {"password": "ab#cd", "options": "a,b",
                    "quoted": "say \\"hi\\", ok", "apostrophe": "it's", "padded": " lead", "empty": "",
                    "both": "it's \\"x\\"", "engine": "mysql"}}]}]}]""");

        assertEquals("""
                [desktop]
                [[database]]
                password="ab#cd"
                options="a,b"
                quoted='say "hi", ok'
                apostrophe=it's
                padded=" lead"
                empty=""
                both='''it's "x"'''
                engine=mysql
                """, EmrHue.clusterIni(values));
    }

    @Test
    void huesPortIsItsHueIniDesktopHttpPortOrHuesOwn() {
        assertEquals(8888, EmrHue.port(hueIni("[]")));
        assertEquals(8888, EmrHue.port(hueIni("""
                [{"Classification": "hue-ini", "Properties": {"http_port": "9999"}}]""")));
        assertEquals(18888, EmrHue.port(hueIni("""
                [{"Classification": "hue-ini", "Configurations": [{"Classification": "desktop",
                  "Properties": {"http_port": " 18888 "}}]}]""")));
        for (String notAPort : List.of("not-a-port", "0", "65536")) {
            assertEquals(8888, EmrHue.port(hueIni("""
                    [{"Classification": "hue-ini", "Configurations": [{"Classification": "desktop",
                      "Properties": {"http_port": "%s"}}]}]""".formatted(notAPort))), notAPort);
        }
    }

    @Test
    void hueServesHttpsWhereItsHueIniDesktopNamesBothACertificateAndAPrivateKey() {
        String desktop = """
                [{"Classification": "hue-ini", "Configurations": [{"Classification": "desktop",
                  "Properties": {%s}}]}]""";
        assertTrue(EmrHue.https(hueIni(desktop.formatted(
                "\"ssl_certificate\": \"/etc/hue/cert.pem\", \"ssl_private_key\": \"/etc/hue/key.pem\""))));
        // Either alone, or one empty, which Hue reads as none, and it serves plain HTTP.
        assertFalse(EmrHue.https(hueIni(desktop.formatted("\"ssl_certificate\": \"/etc/hue/cert.pem\""))));
        assertFalse(EmrHue.https(hueIni(desktop.formatted("\"ssl_private_key\": \"/etc/hue/key.pem\""))));
        assertFalse(EmrHue.https(hueIni(desktop.formatted(
                "\"ssl_certificate\": \"/etc/hue/cert.pem\", \"ssl_private_key\": \"\""))));
        assertFalse(EmrHue.https(hueIni("[]")));
        // Outside desktop, Hue does not read them.
        assertFalse(EmrHue.https(hueIni("""
                [{"Classification": "hue-ini", "Properties": {"ssl_certificate": "/etc/hue/cert.pem",
                  "ssl_private_key": "/etc/hue/key.pem"}}]""")));
    }

    @Test
    void huesImageIsTheTemplateWithTheReleasesHueVersion() {
        assertEquals("gethue/hue:4.11.0", EmrHue.image("gethue/hue:%s", "4.11.0"));
        assertEquals("mirror/hue:pinned", EmrHue.image("mirror/hue:pinned", "4.11.0"));
    }

    @Test
    void huesContainerWritesFlocisFileThenTheClustersAfterItsImagesOwnBeforeItStarts() {
        // Hue reads its configuration folder's .ini files in the order of their names, a later one winning: the
        // image's hue.ini and z-hue-overrides.ini, then Floci's, then the cluster's.
        List<String> files = new ArrayList<>(List.of(EmrHue.CLUSTER_INI, "hue.ini", EmrHue.FLOCI_INI,
                "z-hue-overrides.ini"));
        files.sort(null);
        assertEquals(List.of("hue.ini", "z-hue-overrides.ini", EmrHue.FLOCI_INI, EmrHue.CLUSTER_INI), files);
        // As root: the key, readable by Hue's user alone, and all the volume holds given to that user, whatever user
        // an earlier image wrote it as, the .ini files, the hive-site.xml where there is one, in the folder Hue reads
        // it from, and the node's PEM private key given to that user where the container holds it, then Hue's own
        // start as that user.
        assertEquals("""
                [ -s /var/lib/hue/secret_key ] || (umask 077 && head -c 48 /dev/urandom | base64 -w 0 \
                > /var/lib/hue/secret_key.new && mv /var/lib/hue/secret_key.new /var/lib/hue/secret_key) || exit
                chown -R hue:hue /var/lib/hue || exit
                printf '%s\\n' "$FLOCI_HUE_INI" > /usr/share/hue/desktop/conf/zy-floci.ini || exit
                printf '%s\\n' "$FLOCI_HUE_CLUSTER_INI" > /usr/share/hue/desktop/conf/zz-cluster.ini || exit
                [ -z "${FLOCI_HUE_HIVE_SITE:-}" ] || { mkdir -p "$FLOCI_HUE_HIVE_CONF" && printf '%s' \
                "$FLOCI_HUE_HIVE_SITE" > "$FLOCI_HUE_HIVE_CONF/hive-site.xml"; } || exit
                [ ! -f /emr/instance-controller/emr-encryption/privateKey.pem ] \
                || chown hue:hue /emr/instance-controller/emr-encryption/privateKey.pem || exit
                exec runuser -u hue -- ./startup.sh
                """, EmrHue.ENTRYPOINT);
    }

    @Test
    void theClustersNodesLetHuesUserActForAnyUserFromAnyHost() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("hadoop.proxyuser.hue.hosts", "*");
        expected.put("hadoop.proxyuser.hue.groups", "*");
        assertEquals(List.copyOf(expected.entrySet()), List.copyOf(EmrHue.PROXY_USER.entrySet()));
    }

    private static EmrHue.Section hueIni(String configurations) {
        return EmrSparkSteps.hueIni(configurations, JSON);
    }
}
