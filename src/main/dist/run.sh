#!/usr/bin/env bash
. /etc/profile

set -e
SERVER=`hostname -s | tr '[a-z]' '[A-Z]'`
if [ "$SERVER" == "REED" ]; then
  EMAILLIST="jrsmith@mcw.edu mtutaj@mcw.edu"
else
  EMAILLIST=mtutaj@mcw.edu
fi

APPNAME=goc-annotation-pipeline
APPDIR=/home/rgddata/pipelines/$APPNAME
APPDATADIR=$APPDIR/data
FTP_UPLOAD_DIR=/home/rgddata/data_release
DATE_EXT=`date +%Y%m%d`
FILENAME=gene_association.rgd
PROTEIN_FILE=gene_protein_association.rgd
GPAD_FILE=rgd.gpad
GITHUBDIR=github/rgd-annotation-files

echo "=== Archive the old file in data directory  ==="
cp $APPDATADIR/$FILENAME $APPDATADIR/$FILENAME.$DATE_EXT
cp $APPDATADIR/$PROTEIN_FILE $APPDATADIR/$PROTEIN_FILE.$DATE_EXT

cd $APPDIR



java -Dspring.config=$APPDIR/../properties/default_db2.xml \
    -Dlog4j.configurationFile=file://$APPDIR/properties/log4j2.xml \
    -jar lib/${APPNAME}.jar "$@"

mailx -s "[$SERVER]GOC Ontology pipeline - Summary Report " $EMAILLIST<logs/summary.log


if [ "$SERVER" == "REED" ]; then
#
# Submit the final file to RGD GITHUB (GOC is pulling it from RGD GITHUB)
#

  echo "=== Copy new file to github directory ==="
  cp data/$FILENAME $GITHUBDIR
  cp data/$PROTEIN_FILE $GITHUBDIR
  cp data/$GPAD_FILE $GITHUBDIR

  cd $GITHUBDIR
  echo "=== Compress new file in github directory ==="
  gzip --force $FILENAME
  gzip --force $PROTEIN_FILE
  gzip --force $GPAD_FILE

  echo "=== Checkin the file to github ==="
  git add $FILENAME.gz
  git add $GPAD_FILE.gz

  echo "=== Committing the file to github ==="
  git commit -m "weekly commit for $DATE_EXT"

  echo "=== Fetch and pull the file from github ==="
  git fetch
  git pull origin master

  echo "=== Pushing the new file to github ==="
  git push origin master

fi

echo "=== Copy the file to FTP directory  ==="
cp $FILENAME.gz $FTP_UPLOAD_DIR
cp $PROTEIN_FILE.gz $FTP_UPLOAD_DIR
cp $GPAD_FILE.gz $FTP_UPLOAD_DIR
