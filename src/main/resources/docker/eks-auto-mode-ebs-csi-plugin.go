// EKS Auto Mode's EBS capability is the upstream driver registered as ebs.csi.eks.amazonaws.com. The driver takes
// another name only from a plugin compiled into it. As on AWS (measured), its volumes and nodes also carry the
// eks.amazonaws.com/compute-type=auto topology segment, so a volume is placed only on Auto Mode nodes, and its
// volumes don't carry the ebs.csi.aws.com/cluster-name tag the self-managed driver adds. Floci sets
// FLOCI_COMPUTE_TYPE_TOPOLOGY=false for a cluster whose node isn't an Auto Mode node (Auto Mode turned on after the
// cluster was created): its volumes and that node then leave the segment out, so the node takes them unrelabelled.
package plugin

import (
	"context"
	"os"
	"slices"

	"github.com/aws/aws-sdk-go-v2/aws"
	"github.com/aws/aws-sdk-go-v2/service/ec2"
	"github.com/aws/aws-sdk-go-v2/service/ec2/types"
	"github.com/kubernetes-sigs/aws-ebs-csi-driver/pkg/util"
	"github.com/prometheus/client_golang/prometheus"
)

const selfManagedClusterNameTag = "ebs.csi.aws.com/cluster-name"

//nolint:gochecknoinits
func init() {
	loadPlugin(&autoModePlugin{})
}

type autoModePlugin struct {
	ebsCsiPluginBase
}

type autoModeEC2Client struct {
	ec2ClientBase
}

func (p *autoModePlugin) Init(_ string, _ *prometheus.Registry) error {
	return nil
}

func (p *autoModePlugin) GetDriverName() string {
	return "ebs.csi.eks.amazonaws.com"
}

func (p *autoModePlugin) GetDiskTopologySegments() map[string]string {
	return computeTypeSegments()
}

func (p *autoModePlugin) GetNodeTopologySegments() map[string]string {
	return computeTypeSegments()
}

func computeTypeSegments() map[string]string {
	if os.Getenv("FLOCI_COMPUTE_TYPE_TOPOLOGY") == "false" {
		return map[string]string{}
	}
	return map[string]string{"eks.amazonaws.com/compute-type": "auto"}
}

func (p *autoModePlugin) GetEC2Client(cfg aws.Config, optFns ...func(*ec2.Options)) util.EC2API {
	client := &autoModeEC2Client{}
	client.init(cfg, optFns...)
	return client
}

func (c *autoModeEC2Client) CreateVolume(ctx context.Context, params *ec2.CreateVolumeInput, optFns ...func(*ec2.Options)) (*ec2.CreateVolumeOutput, error) {
	for i := range params.TagSpecifications {
		params.TagSpecifications[i].Tags = slices.DeleteFunc(params.TagSpecifications[i].Tags, func(t types.Tag) bool {
			return aws.ToString(t.Key) == selfManagedClusterNameTag
		})
	}
	return c.client.CreateVolume(ctx, params, optFns...)
}
