# goc-annotation-pipeline
Generate rat GO annotation files for submission to the GO Consortium (GOC):
GAF 2.2 (gene_association.rgd), GPAD 2.0 (rgd.gpad) and GPI 2.0 (rgd.gpi).

Candidate GO annotations in RGD are always passed through QC with rules described here:
https://github.com/geneontology/go-site/tree/master/metadata/rules. All annotations violating
any of these rules are reported in the summary email and excluded from submission to GOC.

GO QC reports: https://current.geneontology.org/reports/index.html

GAF file:

- annotations without a qualifier are supplied with GO default qualifiers: 'enables' (MF), 'involved_in' (BP),
    'part_of' (CC: protein-containing complex GO:0032991 and its descendants), 'located_in' (other CC terms)
- special processing for RAT ISO annotations (REF_RGD_ID=1624291):
    all original GO_REFs are removed; GO_REF:0000121 is put instead
    (GO_REF:0000121: 'RGD ISO annotations to rat from other mammalian species')

GPAD file (rgd.gpad), written in the same run as the GAF file (run.sh):

- contains the same RGD annotations as gene_association.rgd, in GPAD 2.0 format
  (spec: https://github.com/geneontology/go-annotation/blob/master/specs/gpad-gpi-2-0.md)
- GAF qualifiers and annotation extension relations are converted to relation ids (RO, BFO, GOREL),
  and GO evidence codes to ECO ids; both mappings are configured in AppConfigure.xml
- annotations to genes not exported to the GPI file are excluded (every GPAD object must be in the GPI file)
- the GPI file is gene-centric, so GAF gene product form ids (column 17) are dropped
- excluded annotations and dropped annotation extensions are listed in logs/gpad.log

GPI file (rgd.gpi), written by generate_gpi_file.sh (option --generateGpiFile):

- active rat genes with a GPI-compatible SO type, in GPI 2.0 format
